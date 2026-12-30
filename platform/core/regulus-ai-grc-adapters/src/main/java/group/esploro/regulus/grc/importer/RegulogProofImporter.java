package group.esploro.regulus.grc.importer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import group.esploro.regulus.grc.EvidenceKind;
import group.esploro.regulus.grc.GrcEvidenceEnvelope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Imports regulog proof records ({@code <proof_id>.json}) from a directory into
 * {@link GrcEvidenceEnvelope} records, one envelope per rule pack digest.
 *
 * <p>An {@code mpl.interaction} record (mpl's tool-call proof record: {@code inputs.kind =
 * "mpl.interaction"}, with {@code inputs.tool}, {@code inputs.actor}, and
 * {@code verdict.closegate} / {@code verdict.regulus} decisions) becomes one envelope instead:
 * tool and actor, the closegate and regulus decisions, and the record's {@code record_sha256}.
 * The record hash is recomputed from the record body (see {@link ProofRecordCanonicalJson})
 * before anything else.
 *
 * <p><strong>Linking.</strong> mpl puts the record's {@code record_sha256} on the
 * {@code tool_execution} audit event it posts to regulus. {@link #read(Path, Path)} takes the
 * regulus audit chain export (the sealed-event JSONL {@code regulus audit verify} reads),
 * checks its seal with the same verifier, and links a verified record to the one
 * {@code TOOL_EXECUTION} event whose details carry its hash. Nothing is dropped when a link
 * cannot be made: the envelope carries {@code result="fail"} and a
 * {@code attributes.finding} saying why:
 *
 * <ul>
 *   <li>{@code record-sha256-mismatch} — the record does not match its own hash
 *       ({@code tampered=true}); it is never linked, even if an event carries that hash;
 *   <li>{@code audit-chain-unverified} — the chain export's seal did not verify (or it held
 *       no events); nothing is linked;
 *   <li>{@code missing-audit-link} — the chain verifies but no {@code TOOL_EXECUTION} event
 *       carries this record's hash (also used by the one-argument {@link #read(Path)}, which
 *       has no chain to look in);
 *   <li>{@code ambiguous-audit-link} — two or more such events carry it; no event is picked
 *       and their ids are listed in {@code attributes.audit_event_ids}.
 * </ul>
 *
 * <p>A record's envelope has {@code result="pass"} only when the record verified, linked to
 * exactly one event, and mpl forwarded the call ({@code verdict.forwarded}). Raw tool
 * arguments are never read into evidence: only {@code inputs.arguments_sha256} is carried.
 */
public final class RegulogProofImporter implements EvidenceImporter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger log = LoggerFactory.getLogger(RegulogProofImporter.class);

    private static final String MPL_INTERACTION = "mpl.interaction";
    private static final Set<String> CLOSEGATE_REFUSALS = Set.of("deny", "requires_human_approval");
    private static final Set<String> REGULUS_REFUSALS = Set.of(
            "block", "deny", "require_confirmation", "halt");

    private static final Set<String> KNOWN_VERDICT_KEYS = Set.of(
            "schema", "verdict", "compliant", "violations", "principle_assessments",
            "escalation_required", "escalation_reasons", "regulations_cited",
            "regulations_considered", "regulations_retrieved", "derivation_steps",
            "audit_trail", "engines_run", "engines_consistent", "proof_id",
            "verification_time_ms", "profile_defaults", "decision_id", "citations");

    @Override
    public String format() {
        return "regulog-proof-dir";
    }

    @Override
    public List<GrcEvidenceEnvelope> read(Path directory) throws IOException {
        return read(directory, null);
    }

    /**
     * Reads a directory of proof records, linking {@code mpl.interaction} records into the
     * audit chain export at {@code auditChain}. With {@code auditChain} null this is the
     * one-argument {@link #read(Path)}: mpl records are imported and reported as
     * {@code missing-audit-link}, since there is no chain to look in.
     */
    public List<GrcEvidenceEnvelope> read(Path directory, Path auditChain) throws IOException {
        if (!Files.isDirectory(directory)) {
            throw new IOException("not a directory: " + directory);
        }
        AuditChainLink chain = null;
        if (auditChain != null) {
            chain = AuditChainLink.read(auditChain);
            if (!chain.verified()) {
                log.warn("audit chain {} does not verify ({}); no record will be linked to it",
                        auditChain, chain.failure());
            }
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(directory)) {
            files = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }
        List<GrcEvidenceEnvelope> envelopes = new ArrayList<>();
        for (Path file : files) {
            String name = file.getFileName().toString();
            try {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                JsonNode record = MAPPER.readTree(text);
                if (record == null || !record.isObject()) {
                    throw new IOException("expected a JSON object");
                }
                envelopes.addAll(toEnvelopes(text, record, chain));
            } catch (IOException | RuntimeException e) {
                throw new IOException(name + ": " + e.getMessage(), e);
            }
        }
        logFindings(directory, envelopes);
        return envelopes;
    }

    private List<GrcEvidenceEnvelope> toEnvelopes(
            String recordText, JsonNode record, AuditChainLink chain) throws IOException {
        String proofId = text(record, "proof_id");
        if (proofId == null) {
            throw new IOException("missing proof_id");
        }
        String evaluatedAt = text(record, "evaluated_at");
        if (evaluatedAt == null) {
            throw new IOException("missing evaluated_at");
        }
        Instant occurredAt;
        try {
            occurredAt = Instant.parse(evaluatedAt);
        } catch (RuntimeException e) {
            throw new IOException("invalid evaluated_at: " + evaluatedAt, e);
        }
        if (MPL_INTERACTION.equals(text(record.path("inputs"), "kind"))) {
            return List.of(toMplEnvelope(recordText, record, proofId, occurredAt, chain));
        }

        JsonNode verdict = record.path("verdict");
        if (!verdict.isObject()) {
            throw new IOException("missing verdict");
        }
        String verdictValue = text(verdict, "verdict");
        if (verdictValue == null) {
            throw new IOException("missing verdict.verdict");
        }
        String normalizedVerdict = verdictValue.toLowerCase(Locale.ROOT);
        EvidenceKind kind = switch (normalizedVerdict) {
            case "blocked", "escalated", "refused" -> EvidenceKind.POLICY_ENFORCEMENT;
            case "released" -> EvidenceKind.CONTROL_TEST;
            default -> EvidenceKind.CONTROL_TEST;
        };

        String clause = firstCitation(verdict);
        String actor = text(record.path("inputs"), "actor");
        if (actor == null) {
            actor = "regulog";
        }
        String regulogVersion = text(record, "regulog_version");
        String decisionId = text(verdict, "decision_id");

        Map<String, Object> verdictRaw = new LinkedHashMap<>();
        verdict.fields().forEachRemaining(entry -> {
            if (!KNOWN_VERDICT_KEYS.contains(entry.getKey())) {
                verdictRaw.put(entry.getKey(), MAPPER.convertValue(entry.getValue(), Object.class));
            }
        });

        JsonNode digests = record.path("rule_pack_digests");
        if (!digests.isObject() || digests.isEmpty()) {
            throw new IOException("missing rule_pack_digests");
        }

        List<GrcEvidenceEnvelope> envelopes = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> fields = digests.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("source", "regulog");
            attributes.put("verdict", verdictValue);
            attributes.put("rule_pack_digest", entry.getValue().asText());
            putIfPresent(attributes, "regulog_version", regulogVersion);
            putIfPresent(attributes, "decision_id", decisionId);
            if (!verdictRaw.isEmpty()) {
                attributes.put("verdict_raw", verdictRaw);
            }
            envelopes.add(new GrcEvidenceEnvelope(
                    proofId,
                    occurredAt,
                    "regulog-rule-pack",
                    entry.getKey(),
                    null,
                    clause,
                    kind,
                    actor,
                    "pass",
                    attributes,
                    null));
        }
        return envelopes;
    }

    /**
     * One {@code mpl.interaction} record as one envelope, with its record hash checked, its
     * link to the {@code tool_execution} audit event resolved and any finding recorded.
     */
    private GrcEvidenceEnvelope toMplEnvelope(
            String recordText, JsonNode record, String proofId, Instant occurredAt,
            AuditChainLink chain) throws IOException {
        JsonNode verdict = record.path("verdict");
        if (!verdict.isObject()) {
            throw new IOException("missing verdict");
        }
        JsonNode inputs = record.path("inputs");
        JsonNode closegate = verdict.path("closegate");
        JsonNode regulus = verdict.path("regulus");
        boolean hasClosegate = closegate.isObject();
        boolean hasRegulus = regulus.isObject();

        String storedSha256 = text(record, "record_sha256");
        String computedSha256 = ProofRecordCanonicalJson.recordSha256(recordText);
        boolean recordVerified = computedSha256.equals(storedSha256);

        String finding = null;
        URI auditLink = null;
        List<String> auditEventIds = List.of();
        if (!recordVerified) {
            finding = "record-sha256-mismatch";
        } else if (chain == null) {
            finding = "missing-audit-link";
        } else if (!chain.verified()) {
            finding = "audit-chain-unverified";
        } else {
            List<String> matches = chain.toolExecutions(computedSha256);
            if (matches.isEmpty()) {
                finding = "missing-audit-link";
            } else if (matches.size() == 1) {
                auditLink = URI.create("regulus-audit://" + matches.get(0));
            } else {
                finding = "ambiguous-audit-link";
                auditEventIds = matches;
            }
        }

        boolean forwarded = verdict.path("forwarded").asBoolean(false);
        boolean refused = !forwarded
                || (hasClosegate && CLOSEGATE_REFUSALS.contains(text(closegate, "decision")))
                || (hasRegulus && REGULUS_REFUSALS.contains(text(regulus, "decision")));
        EvidenceKind kind = refused ? EvidenceKind.POLICY_ENFORCEMENT : EvidenceKind.CONTROL_TEST;
        String result = recordVerified && auditLink != null && forwarded ? "pass" : "fail";

        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("source", "mpl");
        putIfPresent(attributes, "tool", text(inputs, "tool"));
        putIfPresent(attributes, "server", text(inputs, "server"));
        putIfPresent(attributes, "protocol", text(inputs, "protocol"));
        putIfPresent(attributes, "method", text(inputs, "method"));
        if (hasClosegate) {
            putIfPresent(attributes, "closegate_decision", text(closegate, "decision"));
            putIfPresent(attributes, "closegate_decided_by", text(closegate, "decided_by"));
            JsonNode auditId = closegate.path("audit_id");
            if (!auditId.isMissingNode() && !auditId.isNull()) {
                attributes.put("closegate_audit_id", MAPPER.convertValue(auditId, Object.class));
            }
        }
        if (hasRegulus) {
            putIfPresent(attributes, "regulus_decision", text(regulus, "decision"));
        }
        attributes.put("forwarded", forwarded);
        putIfPresent(attributes, "record_sha256", storedSha256);
        attributes.put("record_sha256_verified", recordVerified);
        if (!recordVerified) {
            attributes.put("record_sha256_computed", computedSha256);
            attributes.put("tampered", true);
        }
        putIfPresent(attributes, "arguments_sha256", text(inputs, "arguments_sha256"));
        putIfPresent(attributes, "finding", finding);
        if (!auditEventIds.isEmpty()) {
            attributes.put("audit_event_ids", auditEventIds);
        }

        String control = hasRegulus ? text(regulus, "control") : null;
        String clause = hasRegulus ? text(regulus, "clause") : null;
        String actor = text(inputs, "actor");

        return new GrcEvidenceEnvelope(
                proofId,
                occurredAt,
                "mpl",
                control != null ? control : MPL_INTERACTION,
                null,
                clause,
                kind,
                actor != null ? actor : "mpl",
                result,
                attributes,
                auditLink);
    }

    /** One INFO line with the finding counts, so a large import's report is legible at a glance. */
    private static void logFindings(Path directory, List<GrcEvidenceEnvelope> envelopes) {
        Map<String, Integer> findings = new TreeMap<>();
        int linked = 0;
        for (GrcEvidenceEnvelope envelope : envelopes) {
            Object finding = envelope.attributes().get("finding");
            if (finding instanceof String name) {
                findings.merge(name, 1, Integer::sum);
            }
            if (envelope.auditEventLink() != null) {
                linked++;
            }
        }
        if (findings.isEmpty() && linked == 0) {
            return;
        }
        log.info("regulog proof import from {}: {} envelopes, {} linked, findings {}",
                directory, envelopes.size(), linked, findings);
    }

    private static String firstCitation(JsonNode verdict) {
        for (String key : new String[]{"citations", "regulations_cited"}) {
            JsonNode node = verdict.path(key);
            if (node.isTextual() && !node.asText().isBlank()) {
                return node.asText();
            }
            if (node.isArray() && !node.isEmpty() && node.get(0).isTextual()) {
                return node.get(0).asText();
            }
        }
        return null;
    }

    private static String text(JsonNode parent, String field) {
        JsonNode value = parent.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    private static void putIfPresent(Map<String, Object> attributes, String key, String value) {
        if (value != null) {
            attributes.put(key, value);
        }
    }
}
