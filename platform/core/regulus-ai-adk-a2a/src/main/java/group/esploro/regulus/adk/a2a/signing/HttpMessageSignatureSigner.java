package group.esploro.regulus.adk.a2a.signing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import group.esploro.regulus.identity.Claims;
import group.esploro.regulus.identity.Identity;
import group.esploro.regulus.identity.Jurisdiction;
import group.esploro.regulus.identity.Principal;
import group.esploro.regulus.identity.crypto.Ed25519;
import group.esploro.regulus.identity.crypto.KeyProvider;
import group.esploro.regulus.identity.crypto.SigningKey;
import group.esploro.regulus.identity.crypto.VerificationKey;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;

/**
 * RFC 9421 (HTTP Message Signatures) implementation of {@link A2ARequestSigner}
 * using Ed25519 keys provided by a {@link KeyProvider}.
 *
 * <p>The signature base covers, in order:
 * <ol>
 *   <li>{@code "@method"} — request method, as sent</li>
 *   <li>{@code "@target-uri"} — full target URI</li>
 *   <li>{@code "content-digest"} — {@code sha-256=:...:} of the body (RFC 9530)</li>
 *   <li>{@code "regulus-tenant"} — caller's tenant id</li>
 *   <li>{@code "regulus-correlation-id"} — request correlation id</li>
 *   <li>{@code "regulus-identity-adapter"} — adapter that minted the caller</li>
 *   <li>{@code "regulus-identity"} — base64url JSON snapshot of the caller's {@link Identity},
 *       so the verifier reconstructs the same principal, claims and provenance the signer saw</li>
 * </ol>
 *
 * <p>Replay protection: each signature carries a random {@code nonce} and a {@code created}
 * timestamp. Verifiers reject nonces seen within the {@code replayWindow} and timestamps
 * drifting more than the window from the local clock. Seen nonces are held in a bounded
 * {@link ConcurrentHashMap} with an insertion-order expiry queue, so checks are O(1) amortised.
 *
 * <p>After the signature is verified, the asserted tenant and identity adapter are checked against
 * the {@link KeyBindingPolicy}: a key with no binding, or a caller outside it, is rejected.
 *
 * <p>Key material is read through {@link KeyProvider}; the default JCA provider hands out
 * {@code SigningKey}/{@code VerificationKey} handles whose material is a
 * {@link java.security.PrivateKey}/{@link java.security.PublicKey} for Ed25519.
 *
 * <p>Instances are thread-safe. The nonce cache is per-signer instance, so one instance must
 * verify every inbound call for a peer.
 */
public final class HttpMessageSignatureSigner implements A2ARequestSigner {

    static final String SIGNATURE_LABEL = "sig1";
    static final String HEADER_SIGNATURE_INPUT = "Signature-Input";
    static final String HEADER_SIGNATURE = "Signature";
    static final String HEADER_CONTENT_DIGEST = "Content-Digest";
    static final String HEADER_TENANT = "Regulus-Tenant";
    static final String HEADER_CORRELATION_ID = "Regulus-Correlation-Id";
    static final String HEADER_IDENTITY_ADAPTER = "Regulus-Identity-Adapter";
    static final String HEADER_IDENTITY = "Regulus-Identity";

    private static final String ALGORITHM = "ed25519";
    private static final String DIGEST_ALGORITHM = "sha-256";
    private static final int NONCE_BYTES = 16;

    private static final List<String> COVERED_COMPONENTS = List.of(
            "@method",
            "@target-uri",
            "content-digest",
            "regulus-tenant",
            "regulus-correlation-id",
            "regulus-identity-adapter",
            "regulus-identity");

    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final KeyProvider keyProvider;
    private final KeyBindingPolicy keyBindings;
    private final Duration replayWindow;
    private final Clock clock;
    private final NonceCache seenNonces = new NonceCache();

    public HttpMessageSignatureSigner(
            KeyProvider keyProvider, KeyBindingPolicy keyBindings, Duration replayWindow, Clock clock) {
        this.keyProvider = Objects.requireNonNull(keyProvider, "keyProvider");
        this.keyBindings = Objects.requireNonNull(keyBindings, "keyBindings");
        this.replayWindow = replayWindow == null ? Duration.ofMinutes(5) : replayWindow;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public HttpMessageSignatureSigner(
            KeyProvider keyProvider, KeyBindingPolicy keyBindings, Duration replayWindow) {
        this(keyProvider, keyBindings, replayWindow, Clock.systemUTC());
    }

    public HttpMessageSignatureSigner(KeyProvider keyProvider, KeyBindingPolicy keyBindings) {
        this(keyProvider, keyBindings, Duration.ofMinutes(5), Clock.systemUTC());
    }

    public KeyProvider keyProvider() { return keyProvider; }

    public Duration replayWindow() { return replayWindow; }

    @Override
    public SignedEnvelope sign(A2AEnvelope envelope, Identity caller) {
        Objects.requireNonNull(envelope, "envelope");
        Objects.requireNonNull(caller, "caller");

        String keyId = requireText("keyId", keyProvider.defaultSigningKeyId());
        SigningKey signingKey = Objects.requireNonNull(
                keyProvider.signingKey(keyId), "keyProvider returned no signing key for '" + keyId + "'");

        String contentDigest = contentDigest(envelope.body());
        String correlationId = envelope.headers().entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(HEADER_CORRELATION_ID))
                .map(entry -> entry.getValue() == null ? "" : entry.getValue().strip())
                .filter(value -> !value.isEmpty())
                .findFirst()
                .orElseGet(() -> UUID.randomUUID().toString());
        String tenant = requireText("tenant id", caller.claims().tenantId());
        String adapter = requireText("identity adapter", caller.provenance().adapterId());
        String identity = encodeIdentity(caller);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(HEADER_CONTENT_DIGEST, contentDigest);
        headers.put(HEADER_TENANT, tenant);
        headers.put(HEADER_CORRELATION_ID, correlationId);
        headers.put(HEADER_IDENTITY_ADAPTER, adapter);
        headers.put(HEADER_IDENTITY, identity);

        long created = clock.instant().getEpochSecond();
        String nonce = newNonce();
        String signatureParams = signatureParams(COVERED_COMPONENTS, created, keyId, nonce);
        String base = buildSignatureBase(COVERED_COMPONENTS, List.of(
                envelope.method(),
                envelope.targetUri().toString(),
                contentDigest,
                tenant,
                correlationId,
                adapter,
                identity), signatureParams);

        byte[] signature = Ed25519.sign(signingKey, base.getBytes(StandardCharsets.US_ASCII));
        headers.put(HEADER_SIGNATURE_INPUT, SIGNATURE_LABEL + "=" + signatureParams);
        headers.put(HEADER_SIGNATURE, SIGNATURE_LABEL + "=:" + Base64.getEncoder().encodeToString(signature) + ":");
        return new SignedEnvelope(envelope, headers, keyId);
    }

    @Override
    public VerifiedCaller verify(SignedEnvelope signed) throws SignatureException {
        Objects.requireNonNull(signed, "signedEnvelope");
        Map<String, String> headers = effectiveHeaders(signed);

        String signatureInput = requireHeader(headers, HEADER_SIGNATURE_INPUT);
        String signatureField = requireHeader(headers, HEADER_SIGNATURE);
        String signatureParams = memberValue(signatureInput, SIGNATURE_LABEL);
        SignatureMetadata metadata = parseSignatureMetadata(signatureParams);
        byte[] signature = decodeSignature(memberValue(signatureField, SIGNATURE_LABEL));

        Map<String, String> components = new HashMap<>();
        components.put("@method", requireText("method", signed.envelope().method()));
        components.put("@target-uri", requireText("target URI", signed.envelope().targetUri().toString()));
        components.put("content-digest", requireHeader(headers, HEADER_CONTENT_DIGEST));
        components.put("regulus-tenant", requireHeader(headers, HEADER_TENANT));
        components.put("regulus-correlation-id", requireHeader(headers, HEADER_CORRELATION_ID));
        components.put("regulus-identity-adapter", requireHeader(headers, HEADER_IDENTITY_ADAPTER));
        components.put("regulus-identity", requireHeader(headers, HEADER_IDENTITY));

        String base;
        try {
            base = buildSignatureBase(COVERED_COMPONENTS,
                    COVERED_COMPONENTS.stream().map(components::get).toList(), signatureParams);
        } catch (IllegalArgumentException e) {
            throw new SignatureException("signature base cannot be built: " + e.getMessage(), e);
        }

        VerificationKey verificationKey = keyProvider.verificationKey(metadata.keyId());
        boolean valid = verificationKey != null
                && Ed25519.verify(verificationKey, base.getBytes(StandardCharsets.US_ASCII), signature);
        if (!valid) {
            throw new SignatureException("signature does not verify for key '" + metadata.keyId() + "'");
        }

        Instant now = clock.instant();
        Instant signedAt = validatedTimestamp(metadata.created(), now);

        if (!contentDigest(signed.envelope().body()).equals(components.get("content-digest"))) {
            throw new SignatureException("Content-Digest does not match the request body");
        }

        Identity identity = decodeIdentity(components.get("regulus-identity"));
        if (!identity.claims().tenantId().equals(components.get("regulus-tenant"))
                || !identity.provenance().adapterId().equals(components.get("regulus-identity-adapter"))) {
            throw new SignatureException("Regulus-Identity disagrees with the signed tenant or adapter header");
        }
        requireBinding(metadata.keyId(), identity);
        // One second past the window: the timestamp check truncates its lower bound to whole seconds.
        if (seenNonces.seen(metadata.nonce(), signedAt.plus(replayWindow).plusSeconds(1), now)) {
            throw new SignatureException("signature nonce was already used");
        }
        return new VerifiedCaller(identity, signedAt, metadata.keyId());
    }

    private void requireBinding(String keyId, Identity identity) throws SignatureException {
        KeyBinding binding = keyBindings.bindingFor(keyId)
                .orElseThrow(() -> new SignatureException("key '" + keyId + "' has no binding"));
        if (!binding.allowsTenant(identity.claims().tenantId())) {
            throw new SignatureException("key '" + keyId + "' may not assert tenant '"
                    + identity.claims().tenantId() + "'");
        }
        if (!binding.allowsAdapter(identity.provenance().adapterId())) {
            throw new SignatureException("key '" + keyId + "' may not claim identity adapter '"
                    + identity.provenance().adapterId() + "'");
        }
    }

    private Instant validatedTimestamp(long created, Instant now) throws SignatureException {
        long earliest = now.minus(replayWindow).getEpochSecond();
        long latest = now.plus(replayWindow).getEpochSecond();
        if (created < earliest || created > latest) {
            throw new SignatureException("signature created timestamp is outside the replay window");
        }
        return Instant.ofEpochSecond(created);
    }

    private static Map<String, String> effectiveHeaders(SignedEnvelope signed) {
        Map<String, String> headers = new HashMap<>();
        signed.envelope().headers().forEach((name, value) -> headers.put(name.toLowerCase(Locale.ROOT), value));
        signed.signatureHeaders().forEach((name, value) -> headers.put(name.toLowerCase(Locale.ROOT), value));
        return headers;
    }

    private static String requireHeader(Map<String, String> headers, String name) throws SignatureException {
        return Optional.ofNullable(headers.get(name.toLowerCase(Locale.ROOT)))
                .map(String::strip)
                .filter(value -> !value.isEmpty())
                .orElseThrow(() -> new SignatureException("missing " + name + " header"));
    }

    private static String requireText(String what, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(what + " must not be blank");
        }
        return value;
    }

    static String buildSignatureBase(
            List<String> componentNames, List<String> componentValues, String signatureParams) {
        if (componentNames.size() != componentValues.size()) {
            throw new IllegalArgumentException("component names and values differ in size");
        }
        StringBuilder base = new StringBuilder();
        for (int i = 0; i < componentNames.size(); i++) {
            base.append('"')
                    .append(componentNames.get(i))
                    .append("\": ")
                    .append(usableComponentValue(componentNames.get(i), componentValues.get(i)))
                    .append('\n');
        }
        return base.append("\"@signature-params\": ").append(signatureParams).toString();
    }

    private static String usableComponentValue(String name, String value) {
        if (value == null) {
            throw new IllegalArgumentException("component " + name + " is missing");
        }
        boolean printableAscii = value.chars().allMatch(c -> c >= 0x20 && c <= 0x7E);
        if (!printableAscii) {
            throw new IllegalArgumentException("component " + name + " must be printable ASCII without newlines");
        }
        return value;
    }

    private static String signatureParams(List<String> componentNames, long created, String keyId, String nonce) {
        String covered = componentNames.stream()
                .map(name -> "\"" + name + "\"")
                .collect(Collectors.joining(" "));
        return "(" + covered + ")"
                + ";created=" + created
                + ";keyid=" + structuredString(keyId)
                + ";alg=" + structuredString(ALGORITHM)
                + ";nonce=" + structuredString(nonce);
    }

    private static String structuredString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String contentDigest(byte[] body) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
            return DIGEST_ALGORITHM + "=:" + Base64.getEncoder().encodeToString(digest) + ":";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String newNonce() {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
    }

    private static String encodeIdentity(Identity identity) {
        IdentitySnapshot snapshot = new IdentitySnapshot(
                identity.principal().id(),
                identity.principal().displayName(),
                identity.principal().type().name(),
                identity.claims().tenantId(),
                identity.claims().jurisdiction().name(),
                new TreeSet<>(identity.claims().purposeCodes()),
                new TreeSet<>(identity.claims().roles()),
                new TreeSet<>(identity.claims().lawfulBases()),
                new TreeMap<>(identity.claims().extensions()),
                identity.provenance().adapterId(),
                identity.provenance().mintedAt().toString(),
                Optional.ofNullable(identity.provenance().tokenExpiry()).map(Instant::toString).orElse(null),
                identity.provenance().tokenIssuer());
        try {
            byte[] json = JSON.writeValueAsBytes(snapshot);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(json);
        } catch (Exception e) {
            throw new IllegalStateException("Regulus-Identity snapshot cannot be encoded", e);
        }
    }

    private static Identity decodeIdentity(String headerValue) throws SignatureException {
        try {
            byte[] json = Base64.getUrlDecoder().decode(headerValue);
            IdentitySnapshot snapshot = JSON.readValue(json, IdentitySnapshot.class);
            return new Identity(
                    new Principal(
                            snapshot.principalId(),
                            snapshot.principalDisplayName(),
                            Principal.PrincipalType.valueOf(snapshot.principalType())),
                    new Claims(
                            snapshot.tenantId(),
                            Jurisdiction.valueOf(snapshot.jurisdiction()),
                            snapshot.purposeCodes(),
                            snapshot.roles(),
                            snapshot.lawfulBases(),
                            snapshot.extensions()),
                    new Identity.Provenance(
                            snapshot.adapterId(),
                            Instant.parse(snapshot.mintedAt()),
                            Optional.ofNullable(snapshot.tokenExpiry()).map(Instant::parse).orElse(null),
                            snapshot.tokenIssuer()));
        } catch (Exception e) {
            throw new SignatureException("Regulus-Identity header is malformed", e);
        }
    }

    private static String memberValue(String fieldValue, String label) throws SignatureException {
        String prefix = label + "=";
        return splitMembers(fieldValue, ',').stream()
                .filter(member -> member.startsWith(prefix))
                .map(member -> member.substring(prefix.length()).strip())
                .findFirst()
                .orElseThrow(() -> new SignatureException("missing '" + label + "' signature member"));
    }

    private static List<String> splitMembers(String value, char separator) {
        List<String> members = new ArrayList<>();
        int depth = 0;
        int start = 0;
        boolean quoted = false;
        boolean escaped = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (escaped) {
                escaped = false;
            } else if (quoted) {
                escaped = c == '\\';
                quoted = c != '"';
            } else if (c == '"') {
                quoted = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (c == separator && depth == 0) {
                members.add(value.substring(start, i).strip());
                start = i + 1;
            }
        }
        members.add(value.substring(start).strip());
        return members;
    }

    private static SignatureMetadata parseSignatureMetadata(String signatureParams) throws SignatureException {
        int close = closingParen(signatureParams);
        if (close < 0) {
            throw new SignatureException("malformed signature parameters");
        }
        List<String> covered = parseCoveredComponents(signatureParams.substring(1, close));
        if (!covered.equals(COVERED_COMPONENTS)) {
            throw new SignatureException("unsupported covered components: " + covered);
        }
        String parameterPart = signatureParams.substring(close + 1).strip();
        if (!parameterPart.startsWith(";")) {
            throw new SignatureException("signature parameters are missing the parameter list");
        }
        Map<String, String> parameters = new HashMap<>();
        for (String parameter : splitMembers(parameterPart.substring(1), ';')) {
            List<String> pair = splitMembers(parameter, '=');
            if (pair.size() == 2) {
                parameters.put(parameter.substring(0, parameter.indexOf('=')).strip(),
                        unquote(pair.get(1)));
            }
        }
        String keyId = parameters.get("keyid");
        String nonce = parameters.get("nonce");
        String created = parameters.get("created");
        if (keyId == null || keyId.isBlank() || nonce == null || nonce.isBlank() || created == null) {
            throw new SignatureException("signature parameters require created, keyid and nonce");
        }
        if (!ALGORITHM.equals(parameters.get("alg"))) {
            throw new SignatureException("unsupported signature algorithm '" + parameters.get("alg") + "'");
        }
        try {
            return new SignatureMetadata(Long.parseLong(created), keyId, nonce);
        } catch (NumberFormatException e) {
            throw new SignatureException("signature created parameter is not an integer", e);
        }
    }

    private static int closingParen(String signatureParams) throws SignatureException {
        if (!signatureParams.startsWith("(")) {
            throw new SignatureException("signature parameters must start with the covered component list");
        }
        boolean quoted = false;
        boolean escaped = false;
        for (int i = 1; i < signatureParams.length(); i++) {
            char c = signatureParams.charAt(i);
            if (escaped) {
                escaped = false;
            } else if (quoted) {
                escaped = c == '\\';
                quoted = c != '"';
            } else if (c == '"') {
                quoted = true;
            } else if (c == ')') {
                return i;
            }
        }
        return -1;
    }

    private static List<String> parseCoveredComponents(String innerList) throws SignatureException {
        List<String> names = new ArrayList<>();
        int i = 0;
        while (i < innerList.length()) {
            while (i < innerList.length() && Character.isWhitespace(innerList.charAt(i))) {
                i++;
            }
            if (i >= innerList.length()) {
                break;
            }
            if (innerList.charAt(i) != '"') {
                throw new SignatureException("covered component identifiers must be plain strings");
            }
            int end = closingQuote(innerList, i);
            names.add(unescape(innerList.substring(i + 1, end)));
            i = end + 1;
            if (i < innerList.length() && !Character.isWhitespace(innerList.charAt(i))) {
                throw new SignatureException("covered components cannot carry parameters");
            }
        }
        return names;
    }

    private static int closingQuote(String value, int openQuote) throws SignatureException {
        boolean escaped = false;
        for (int i = openQuote + 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (escaped) {
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                return i;
            }
        }
        throw new SignatureException("unterminated quoted string in signature parameters");
    }

    private static String unquote(String value) throws SignatureException {
        if (!value.startsWith("\"")) {
            return value;
        }
        int end = closingQuote(value, 0);
        if (end != value.length() - 1) {
            throw new SignatureException("unexpected trailing characters after quoted parameter");
        }
        return unescape(value.substring(1, end));
    }

    private static String unescape(String value) throws SignatureException {
        if (value.indexOf('\\') < 0) {
            return value;
        }
        StringBuilder result = new StringBuilder(value.length());
        boolean escaped = false;
        for (char c : value.toCharArray()) {
            if (escaped) {
                result.append(c);
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else {
                result.append(c);
            }
        }
        if (escaped) {
            throw new SignatureException("dangling escape in signature parameters");
        }
        return result.toString();
    }

    private static byte[] decodeSignature(String value) throws SignatureException {
        if (value.length() < 2 || value.charAt(0) != ':' || value.charAt(value.length() - 1) != ':') {
            throw new SignatureException("Signature member must be a byte sequence");
        }
        try {
            return Base64.getDecoder().decode(value.substring(1, value.length() - 1));
        } catch (IllegalArgumentException e) {
            throw new SignatureException("Signature member is not valid base64", e);
        }
    }

    private record SignatureMetadata(long created, String keyId, String nonce) {}

    private record IdentitySnapshot(
            String principalId,
            String principalDisplayName,
            String principalType,
            String tenantId,
            String jurisdiction,
            TreeSet<String> purposeCodes,
            TreeSet<String> roles,
            TreeSet<String> lawfulBases,
            TreeMap<String, String> extensions,
            String adapterId,
            String mintedAt,
            String tokenExpiry,
            String tokenIssuer) {}

    private static final class NonceCache {

        private final ConcurrentHashMap<String, Instant> expiryByNonce = new ConcurrentHashMap<>();
        private final ConcurrentLinkedQueue<SeenNonce> insertionOrder = new ConcurrentLinkedQueue<>();

        boolean seen(String nonce, Instant expiresAt, Instant now) {
            purge(now);
            boolean[] replayed = new boolean[1];
            expiryByNonce.compute(nonce, (key, previous) -> {
                if (previous != null && previous.isAfter(now)) {
                    replayed[0] = true;
                    return previous;
                }
                return expiresAt;
            });
            if (!replayed[0]) {
                insertionOrder.add(new SeenNonce(nonce, expiresAt));
            }
            return replayed[0];
        }

        private void purge(Instant now) {
            SeenNonce head;
            while ((head = insertionOrder.peek()) != null && !head.expiresAt().isAfter(now)) {
                insertionOrder.poll();
                expiryByNonce.remove(head.nonce(), head.expiresAt());
            }
        }

        private record SeenNonce(String nonce, Instant expiresAt) {}
    }
}
