package group.esploro.regulus.adk.a2a.signing;

import group.esploro.regulus.identity.Claims;
import group.esploro.regulus.identity.Identity;
import group.esploro.regulus.identity.Jurisdiction;
import group.esploro.regulus.identity.Principal;
import group.esploro.regulus.identity.crypto.Ed25519;
import group.esploro.regulus.identity.crypto.KeyProvider;
import group.esploro.regulus.identity.crypto.SigningKey;
import group.esploro.regulus.identity.crypto.VerificationKey;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpMessageSignatureSignerTest {

    private static final String KEY_ID = "partner-key-2026";
    private static final Duration REPLAY_WINDOW = Duration.ofMinutes(5);
    private static final Instant NOW = Instant.parse("2026-12-18T12:00:00Z");
    private static final byte[] BODY = "{\"jsonrpc\":\"2.0\",\"method\":\"message/send\"}".getBytes(StandardCharsets.UTF_8);

    private final KeyProvider keyProvider = testKeyProvider();
    private final MutableClock clock = new MutableClock(NOW);
    private final HttpMessageSignatureSigner signer = signerBoundTo(KeyBinding.tenants("acme-bank"));

    @Test
    void acceptsAnyOfTheTenantsBoundToTheKey() throws Exception {
        HttpMessageSignatureSigner bound = signerBoundTo(KeyBinding.tenants("acme-bank", "beta-bank"));

        VerifiedCaller verified = bound.verify(bound.sign(envelope(BODY, Map.of()), caller("beta-bank", "partner-oidc")));

        assertThat(verified.identity().claims().tenantId()).isEqualTo("beta-bank");
    }

    @Test
    void rejectsAValidlySignedTenantOutsideTheKeysBinding() {
        SignedEnvelope signed = signer.sign(envelope(BODY, Map.of()), caller("other-bank", "partner-oidc"));

        assertThatThrownBy(() -> signer.verify(signed))
                .isInstanceOf(SignatureException.class)
                .hasMessageContaining("may not assert tenant 'other-bank'");
    }

    @Test
    void rejectsAKeyWithNoBinding() {
        HttpMessageSignatureSigner unbound = new HttpMessageSignatureSigner(
                keyProvider, KeyBindingPolicy.of(Map.of()), REPLAY_WINDOW, clock);
        SignedEnvelope signed = unbound.sign(envelope(BODY, Map.of()), caller("acme-bank", "partner-oidc"));

        assertThatThrownBy(() -> unbound.verify(signed))
                .isInstanceOf(SignatureException.class)
                .hasMessageContaining("has no binding");
    }

    @Test
    void anyTenantOptInAcceptsEveryTenant() throws Exception {
        HttpMessageSignatureSigner open = signerBoundTo(KeyBinding.anyTenant());

        VerifiedCaller verified = open.verify(open.sign(envelope(BODY, Map.of()), caller("other-bank", "partner-oidc")));

        assertThat(verified.identity().claims().tenantId()).isEqualTo("other-bank");
    }

    @Test
    void restrictsTheIdentityAdaptersAKeyMayClaim() throws Exception {
        HttpMessageSignatureSigner bound =
                signerBoundTo(KeyBinding.tenants("acme-bank").onlyAdapters("partner-oidc"));
        bound.verify(bound.sign(envelope(BODY, Map.of()), caller("acme-bank", "partner-oidc")));
        SignedEnvelope signed = bound.sign(envelope(BODY, Map.of()), caller("acme-bank", "internal-sso"));

        assertThatThrownBy(() -> bound.verify(signed))
                .isInstanceOf(SignatureException.class)
                .hasMessageContaining("identity adapter 'internal-sso'");
    }

    @Test
    void refusesABindingThatNamesNoTenant() {
        assertThatThrownBy(() -> KeyBinding.tenants()).isInstanceOf(IllegalArgumentException.class);
    }

    private HttpMessageSignatureSigner signerBoundTo(KeyBinding binding) {
        return new HttpMessageSignatureSigner(
                keyProvider, KeyBindingPolicy.of(Map.of(KEY_ID, binding)), REPLAY_WINDOW, clock);
    }

    @Test
    void roundTripReturnsTheCallersIdentityAndSignsAValidRequest() throws Exception {
        Identity caller = caller("acme-bank", "partner-oidc");
        A2AEnvelope envelope = envelope(BODY, Map.of("Regulus-Correlation-Id", "corr-123"));

        SignedEnvelope signed = signer.sign(envelope, caller);
        VerifiedCaller verified = signer.verify(signed);

        assertThat(verified.identity()).isEqualTo(caller);
        assertThat(verified.signedAt()).isEqualTo(NOW);
        assertThat(verified.keyId()).isEqualTo(KEY_ID);
        assertThat(signed.keyId()).isEqualTo(KEY_ID);
        assertThat(signed.signatureHeaders()).containsEntry("Regulus-Tenant", "acme-bank")
                .containsEntry("Regulus-Correlation-Id", "corr-123")
                .containsEntry("Regulus-Identity-Adapter", "partner-oidc")
                .containsKey("Regulus-Identity")
                .containsKey("Signature-Input")
                .containsKey("Signature")
                .containsEntry("Content-Digest", expectedDigest(BODY));
        assertThat(signed.signatureHeaders().get("Signature-Input"))
                .startsWith("sig1=(\"@method\" \"@target-uri\" \"content-digest\" \"regulus-tenant\" "
                        + "\"regulus-correlation-id\" \"regulus-identity-adapter\" \"regulus-identity\")")
                .contains(";created=" + NOW.getEpochSecond())
                .contains(";keyid=\"" + KEY_ID + "\"")
                .contains(";alg=\"ed25519\"")
                .contains(";nonce=\"");
        assertThat(signed.signatureHeaders().get("Signature")).matches("sig1=:[A-Za-z0-9+/=]+:");
    }

    @Test
    void generatesACorrelationIdWhenTheEnvelopeHasNone() throws Exception {
        SignedEnvelope signed = signer.sign(envelope(BODY, Map.of()), caller("acme-bank", "partner-oidc"));

        String correlationId = signed.signatureHeaders().get("Regulus-Correlation-Id");

        assertThat(correlationId).isNotBlank();
        assertThat(signer.verify(signed).identity().claims().tenantId()).isEqualTo("acme-bank");
    }

    @Test
    void rejectsAChangedBody() {
        SignedEnvelope signed = signer.sign(envelope(BODY, Map.of()), caller("acme-bank", "partner-oidc"));
        A2AEnvelope tampered = new A2AEnvelope(
                signed.envelope().method(),
                signed.envelope().targetUri(),
                signed.envelope().headers(),
                "{\"jsonrpc\":\"2.0\",\"method\":\"message/tampered\"}".getBytes(StandardCharsets.UTF_8));
        SignedEnvelope changed = new SignedEnvelope(tampered, signed.signatureHeaders(), signed.keyId());

        assertThatThrownBy(() -> signer.verify(changed)).isInstanceOf(SignatureException.class);
    }

    @Test
    void rejectsAChangedCoveredHeader() {
        SignedEnvelope signed = signer.sign(envelope(BODY, Map.of()), caller("acme-bank", "partner-oidc"));
        Map<String, String> tampered = new LinkedHashMap<>(signed.signatureHeaders());
        tampered.put("Regulus-Correlation-Id", "corr-other");
        SignedEnvelope changed = new SignedEnvelope(signed.envelope(), tampered, signed.keyId());

        assertThatThrownBy(() -> signer.verify(changed)).isInstanceOf(SignatureException.class);
    }

    @Test
    void rejectsAChangedTargetUri() {
        SignedEnvelope signed = signer.sign(envelope(BODY, Map.of()), caller("acme-bank", "partner-oidc"));
        A2AEnvelope tampered = new A2AEnvelope(
                signed.envelope().method(),
                URI.create("https://agent.other.example/a2a"),
                signed.envelope().headers(),
                BODY);
        SignedEnvelope changed = new SignedEnvelope(tampered, signed.signatureHeaders(), signed.keyId());

        assertThatThrownBy(() -> signer.verify(changed)).isInstanceOf(SignatureException.class);
    }

    @Test
    void rejectsAReusedNonce() throws Exception {
        SignedEnvelope signed = signer.sign(envelope(BODY, Map.of()), caller("acme-bank", "partner-oidc"));
        signer.verify(signed);

        assertThatThrownBy(() -> signer.verify(signed)).isInstanceOf(SignatureException.class);
    }

    @Test
    void rejectsAReplayAtTheEdgeOfTheWindow() throws Exception {
        SignedEnvelope signed = signer.sign(envelope(BODY, Map.of()), caller("acme-bank", "partner-oidc"));
        signer.verify(signed);
        clock.set(NOW.plus(REPLAY_WINDOW).plusMillis(500));

        assertThatThrownBy(() -> signer.verify(signed))
                .isInstanceOf(SignatureException.class)
                .hasMessageContaining("nonce");
    }

    @Test
    void rejectsACreatedTimestampOlderThanTheReplayWindow() {
        SignedEnvelope signed = signer.sign(envelope(BODY, Map.of()), caller("acme-bank", "partner-oidc"));
        clock.set(NOW.plus(REPLAY_WINDOW).plusSeconds(1));

        assertThatThrownBy(() -> signer.verify(signed)).isInstanceOf(SignatureException.class);
    }

    @Test
    void rejectsACreatedTimestampAheadOfTheReplayWindow() {
        SignedEnvelope signed = signer.sign(envelope(BODY, Map.of()), caller("acme-bank", "partner-oidc"));
        clock.set(NOW.minus(REPLAY_WINDOW).minusSeconds(1));

        assertThatThrownBy(() -> signer.verify(signed)).isInstanceOf(SignatureException.class);
    }

    @Test
    void rejectsASignatureFromAnotherKey() throws Exception {
        SignedEnvelope signed = signer.sign(envelope(BODY, Map.of()), caller("acme-bank", "partner-oidc"));
        KeyPair other = newKeyPair();
        HttpMessageSignatureSigner otherSigner = new HttpMessageSignatureSigner(
                fixedKeyProvider(other, KEY_ID),
                KeyBindingPolicy.of(Map.of(KEY_ID, KeyBinding.tenants("acme-bank"))),
                REPLAY_WINDOW,
                clock);
        SignedEnvelope forged = new SignedEnvelope(
                signed.envelope(), signed.signatureHeaders(), signed.keyId());

        assertThatThrownBy(() -> otherSigner.verify(forged)).isInstanceOf(SignatureException.class);
    }

    @Test
    void rejectsASignedEnvelopeWithoutSignatureHeaders() {
        SignedEnvelope signed = signer.sign(envelope(BODY, Map.of()), caller("acme-bank", "partner-oidc"));
        SignedEnvelope stripped = new SignedEnvelope(signed.envelope(), Map.of(), signed.keyId());

        assertThatThrownBy(() -> signer.verify(stripped)).isInstanceOf(SignatureException.class);
    }

    @Test
    void matchesTheRfc9421AppendixB26Ed25519TestVector() throws Exception {
        List<String> names = List.of(
                "date", "@method", "@path", "@authority", "content-type", "content-length");
        List<String> values = List.of(
                "Tue, 20 Apr 2021 02:07:55 GMT", "POST", "/foo", "example.com", "application/json", "18");
        String params = "(\"date\" \"@method\" \"@path\" \"@authority\" \"content-type\" "
                + "\"content-length\");created=1618884473;keyid=\"test-key-ed25519\"";

        String base = HttpMessageSignatureSigner.buildSignatureBase(names, values, params);

        String expectedBase = "\"date\": Tue, 20 Apr 2021 02:07:55 GMT\n"
                + "\"@method\": POST\n"
                + "\"@path\": /foo\n"
                + "\"@authority\": example.com\n"
                + "\"content-type\": application/json\n"
                + "\"content-length\": 18\n"
                + "\"@signature-params\": " + params;
        assertThat(base).isEqualTo(expectedBase);

        PublicKey rfcPublicKey = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(
                Base64.getDecoder().decode("MCowBQYDK2VwAyEAJrQLj5P/89iXES9+vFgrIy29clF9CC/oPPsw3c5D0bs=")));
        PrivateKey rfcPrivateKey = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(
                Base64.getDecoder().decode("MC4CAQAwBQYDK2VwBCIEIJ+DYvh6SEqVTm50DFtMDoQikTmiCqirVv9mWG9qfSnF")));
        byte[] signature = Base64.getDecoder().decode(
                "wqcAqbmYJ2ji2glfAMaRy4gruYYnx2nEFN2HN6jrnDnQCK1u02Gb04v9EDgwUPiu4A0w6vuQv5lIp5WPpBKRCw==");

        byte[] message = expectedBase.getBytes(StandardCharsets.US_ASCII);
        assertThat(Ed25519.sign(Ed25519.signingKey("test-key-ed25519", rfcPrivateKey), message))
                .isEqualTo(signature);
        assertThat(Ed25519.verify(Ed25519.verificationKey("test-key-ed25519", rfcPublicKey), message, signature))
                .isTrue();
    }

    @Test
    void rejectsATamperedSignatureHeader() {
        SignedEnvelope signed = signer.sign(envelope(BODY, Map.of()), caller("acme-bank", "partner-oidc"));
        Map<String, String> tampered = new LinkedHashMap<>(signed.signatureHeaders());
        String original = tampered.get("Signature");
        tampered.put("Signature", original.substring(0, original.length() - 5) + "AAAA:");

        assertThatThrownBy(() -> signer.verify(new SignedEnvelope(signed.envelope(), tampered, signed.keyId())))
                .isInstanceOf(SignatureException.class);
    }

    private static A2AEnvelope envelope(byte[] body, Map<String, String> headers) {
        return new A2AEnvelope(
                "POST", URI.create("https://agent.partner.example/a2a"), headers, body);
    }

    private static Identity caller(String tenantId, String adapterId) {
        return new Identity(
                new Principal("agent-7", "Partner Agent", Principal.PrincipalType.AGENT),
                new Claims(
                        tenantId,
                        Jurisdiction.EU_UK,
                        Set.of("P1", "P2"),
                        Set.of("agent", "auditor"),
                        Set.of("contract"),
                        Map.of("department", "risk")),
                new Identity.Provenance(
                        adapterId,
                        Instant.parse("2026-12-18T11:59:00Z"),
                        Instant.parse("2026-12-18T12:30:00Z"),
                        "https://idp.partner.example"));
    }

    private static String expectedDigest(byte[] body) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(body);
        return "sha-256=:" + Base64.getEncoder().encodeToString(digest) + ":";
    }

    private static KeyPair newKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");
        return generator.generateKeyPair();
    }

    private static KeyProvider testKeyProvider() {
        try {
            return fixedKeyProvider(newKeyPair(), KEY_ID);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static KeyProvider fixedKeyProvider(KeyPair pair, String keyId) {
        SigningKey signingKey = Ed25519.signingKey(keyId, (PrivateKey) pair.getPrivate());
        VerificationKey verificationKey = Ed25519.verificationKey(keyId, (PublicKey) pair.getPublic());
        return new KeyProvider() {
            @Override
            public SigningKey signingKey(String requested) {
                return keyId.equals(requested) ? signingKey : null;
            }

            @Override
            public VerificationKey verificationKey(String requested) {
                return keyId.equals(requested) ? verificationKey : null;
            }

            @Override
            public String defaultSigningKeyId() {
                return keyId;
            }
        };
    }

    private static final class MutableClock extends Clock {

        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        void set(Instant newInstant) {
            this.instant = newInstant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
