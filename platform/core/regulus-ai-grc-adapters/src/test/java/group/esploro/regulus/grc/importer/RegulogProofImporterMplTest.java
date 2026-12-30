package group.esploro.regulus.grc.importer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import group.esploro.regulus.grc.EvidenceKind;
import group.esploro.regulus.grc.GrcEvidenceEnvelope;
import group.esploro.regulus.observability.audit.AuditEvent;
import group.esploro.regulus.observability.audit.integrity.HashChainAuditChain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * mpl interaction records: import, record-hash verification, linking to the regulus
 * {@code tool_execution} audit event, and the findings when no link can be made.
 *
 * <p>The interaction fixture is mpl's own, from esploro-group/mpl at commit
 * {@code 6db4b4f176af14eb847e6b44016e1bb4b66d52c9},
 * {@code crates/mpl-protocol/tests/fixtures/regulog/rust-written/MPL-fixture-interaction.json}.
 * The tampered and unforwarded cases are derived from it in the test body, not kept as
 * hand-edited files. The {@code regulog-fixtures/} records are mpl's copies of regulog's
 * cross-language fixtures, used to pin the canonical JSON and the record hashes regulog
 * wrote for them.
 */
class RegulogProofImporterMplTest {

    private static final String FIXTURE_DIR =
            "/group/esploro/regulus/grc/importer/mpl-interaction";
    private static final String FIXTURE = FIXTURE_DIR + "/MPL-fixture-interaction.json";
    /** The fixture's record_sha256, as mpl sealed it. */
    private static final String RECORD_SHA256 =
            "3573512f529511ce7d0cc043ac868018706cabdfd530281711e36878c5ea634c";

    private static final ObjectMapper CHAIN_MAPPER = JsonMapper.builder()
            .addModule(new JavaTimeModule())
            .addModule(new Jdk8Module())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build();

    private final RegulogProofImporter importer = new RegulogProofImporter();

    @Test
    void importsAnMplInteractionRecordAndReportsTheMissingLinkWhenNoChainIsGiven(@TempDir Path tmp)
            throws IOException {
        Path dir = proofs(tmp, fixtureText());

        List<GrcEvidenceEnvelope> envelopes = importer.read(dir);

        assertThat(envelopes).hasSize(1);
        GrcEvidenceEnvelope envelope = envelopes.get(0);
        assertThat(envelope.eventId()).isEqualTo("MPL-fixture-interaction");
        assertThat(envelope.occurredAt()).isEqualTo(Instant.parse("2026-12-29T12:00:00Z"));
        assertThat(envelope.controlFrameworkId()).isEqualTo("mpl");
        assertThat(envelope.controlId()).isEqualTo("mpl.interaction");
        assertThat(envelope.regulationClause()).isNull();
        assertThat(envelope.kind()).isEqualTo(EvidenceKind.CONTROL_TEST);
        assertThat(envelope.actor()).isEqualTo("agent:trader-ü");
        assertThat(envelope.result()).isEqualTo("fail");
        assertThat(envelope.auditEventLink()).isNull();
        assertThat(envelope.attributes())
                .containsEntry("source", "mpl")
                .containsEntry("tool", "place_order")
                .containsEntry("server", "broker-mcp:8080")
                .containsEntry("protocol", "mcp")
                .containsEntry("method", "tools/call")
                .containsEntry("forwarded", true)
                .containsEntry("record_sha256", RECORD_SHA256)
                .containsEntry("record_sha256_verified", true)
                .containsEntry("finding", "missing-audit-link")
                .containsEntry("arguments_sha256",
                        "123e9b8e853b7a232d232cba33153fba9fe083e2887d41f8547a380be4bb1afa")
                .doesNotContainKey("tampered");
    }

    @Test
    void linksAVerifiedRecordToTheToolExecutionEventCarryingItsHash(@TempDir Path tmp)
            throws IOException {
        Path dir = proofs(tmp, fixtureText());
        Path chain = chain(tmp.resolve("chain.jsonl"), List.of(
                llmCall("evt-llm-1", "request"),
                toolExecution("evt-tool-1", RECORD_SHA256)));

        List<GrcEvidenceEnvelope> envelopes = importer.read(dir, chain);

        assertThat(envelopes).hasSize(1);
        GrcEvidenceEnvelope envelope = envelopes.get(0);
        assertThat(envelope.result()).isEqualTo("pass");
        assertThat(envelope.kind()).isEqualTo(EvidenceKind.CONTROL_TEST);
        assertThat(envelope.auditEventLink()).isEqualTo(URI.create("regulus-audit://evt-tool-1"));
        assertThat(envelope.attributes())
                .containsEntry("record_sha256_verified", true)
                .doesNotContainKey("finding");
    }

    @Test
    void aChainWithoutAMatchingToolExecutionIsAMissingLinkFinding(@TempDir Path tmp)
            throws IOException {
        Path dir = proofs(tmp, fixtureText());
        Path chain = chain(tmp.resolve("chain.jsonl"),
                List.of(toolExecution("evt-tool-1", "f".repeat(64))));

        List<GrcEvidenceEnvelope> envelopes = importer.read(dir, chain);

        assertThat(envelopes).hasSize(1);
        GrcEvidenceEnvelope envelope = envelopes.get(0);
        assertThat(envelope.result()).isEqualTo("fail");
        assertThat(envelope.auditEventLink()).isNull();
        assertThat(envelope.attributes()).containsEntry("finding", "missing-audit-link");
    }

    @Test
    void aRecordWhoseHashDoesNotVerifyIsTamperedAndNeverLinked(@TempDir Path tmp)
            throws IOException {
        String text = fixtureText();
        String tampered = text.replace("\"tool\": \"place_order\"", "\"tool\": \"cancel_order\"");
        assertThat(tampered).isNotEqualTo(text);
        Path dir = proofs(tmp, tampered);
        // The chain holds an event carrying the hash the record claims; it must not be linked.
        Path chain = chain(tmp.resolve("chain.jsonl"),
                List.of(toolExecution("evt-tool-1", RECORD_SHA256)));

        List<GrcEvidenceEnvelope> envelopes = importer.read(dir, chain);

        assertThat(envelopes).hasSize(1);
        GrcEvidenceEnvelope envelope = envelopes.get(0);
        assertThat(envelope.result()).isEqualTo("fail");
        assertThat(envelope.auditEventLink()).isNull();
        assertThat(envelope.attributes())
                .containsEntry("finding", "record-sha256-mismatch")
                .containsEntry("tampered", true)
                .containsEntry("record_sha256_verified", false)
                .containsEntry("tool", "cancel_order")
                .containsKey("record_sha256_computed");
    }

    @Test
    void twoToolExecutionEventsCarryingTheSameHashAreAmbiguous(@TempDir Path tmp)
            throws IOException {
        Path dir = proofs(tmp, fixtureText());
        Path chain = chain(tmp.resolve("chain.jsonl"), List.of(
                toolExecution("evt-tool-1", RECORD_SHA256),
                toolExecution("evt-tool-2", RECORD_SHA256)));

        List<GrcEvidenceEnvelope> envelopes = importer.read(dir, chain);

        assertThat(envelopes).hasSize(1);
        GrcEvidenceEnvelope envelope = envelopes.get(0);
        assertThat(envelope.result()).isEqualTo("fail");
        assertThat(envelope.auditEventLink()).isNull();
        assertThat(envelope.attributes())
                .containsEntry("finding", "ambiguous-audit-link")
                .containsEntry("audit_event_ids", List.of("evt-tool-1", "evt-tool-2"));
    }

    @Test
    void anUnverifiedChainLinksNothingAndFlagsEveryRecord(@TempDir Path tmp) throws IOException {
        Path dir = proofs(tmp, fixtureText());
        Path chain = chain(tmp.resolve("chain.jsonl"),
                List.of(toolExecution("evt-tool-1", RECORD_SHA256)));
        String valid = Files.readString(chain, StandardCharsets.UTF_8);
        Files.writeString(chain, valid.replace(RECORD_SHA256, "0".repeat(64)),
                StandardCharsets.UTF_8);

        List<GrcEvidenceEnvelope> envelopes = importer.read(dir, chain);

        assertThat(envelopes).hasSize(1);
        GrcEvidenceEnvelope envelope = envelopes.get(0);
        assertThat(envelope.result()).isEqualTo("fail");
        assertThat(envelope.auditEventLink()).isNull();
        assertThat(envelope.attributes())
                .containsEntry("finding", "audit-chain-unverified")
                .containsEntry("record_sha256_verified", true);
    }

    @Test
    void aRefusedCallIsPolicyEnforcementAndNeverPasses(@TempDir Path tmp) throws IOException {
        String text = fixtureText();
        String refused = text.replace("\"forwarded\": true", "\"forwarded\": false");
        assertThat(refused).isNotEqualTo(text);
        String resealed = withComputedHash(refused);
        Path dir = proofs(tmp, resealed);
        Path chain = chain(tmp.resolve("chain.jsonl"),
                List.of(toolExecution("evt-tool-1", ProofRecordCanonicalJson.recordSha256(resealed))));

        List<GrcEvidenceEnvelope> envelopes = importer.read(dir, chain);

        assertThat(envelopes).hasSize(1);
        GrcEvidenceEnvelope envelope = envelopes.get(0);
        assertThat(envelope.kind()).isEqualTo(EvidenceKind.POLICY_ENFORCEMENT);
        assertThat(envelope.result()).isEqualTo("fail");
        assertThat(envelope.auditEventLink()).isNotNull();
        assertThat(envelope.attributes())
                .containsEntry("forwarded", false)
                .containsEntry("record_sha256_verified", true);
    }

    @Test
    void carriesTheClosegateAndRegulusDecisionsIntoTheEnvelope(@TempDir Path tmp) throws IOException {
        String text = fixtureText()
                .replace("\"closegate\": null",
                        "\"closegate\": {\"decision\": \"deny\", \"decided_by\": \"closegate\","
                                + " \"audit_id\": 11, \"reason\": \"POLICY_DENIED\","
                                + " \"rule_source\": \"map#/tools/place_order\","
                                + " \"request_id\": null, \"tool_name\": \"place_order\"}")
                .replace("\"regulus\": null",
                        "\"regulus\": {\"decision\": \"block\", \"control\": \"SYSC-9\","
                                + " \"clause\": \"SYSC 9.1\"}")
                .replace("\"forwarded\": true", "\"forwarded\": false");
        String resealed = withComputedHash(text);
        Path dir = proofs(tmp, resealed);
        Path chain = chain(tmp.resolve("chain.jsonl"),
                List.of(toolExecution("evt-tool-1", ProofRecordCanonicalJson.recordSha256(resealed))));

        GrcEvidenceEnvelope envelope = importer.read(dir, chain).get(0);

        assertThat(envelope.kind()).isEqualTo(EvidenceKind.POLICY_ENFORCEMENT);
        assertThat(envelope.controlId()).isEqualTo("SYSC-9");
        assertThat(envelope.regulationClause()).isEqualTo("SYSC 9.1");
        assertThat(envelope.result()).isEqualTo("fail");
        assertThat(envelope.attributes())
                .containsEntry("closegate_decision", "deny")
                .containsEntry("closegate_decided_by", "closegate")
                .containsEntry("closegate_audit_id", 11)
                .containsEntry("regulus_decision", "block")
                .containsEntry("forwarded", false);
    }

    @Test
    void aMalformedChainLineFailsWithItsLineNumber(@TempDir Path tmp) throws IOException {
        Path dir = proofs(tmp, fixtureText());
        Path chain = tmp.resolve("chain.jsonl");
        Files.writeString(chain, "{not json}\n", StandardCharsets.UTF_8);

        assertThatThrownBy(() -> importer.read(dir, chain))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("line 1");
    }

    @Test
    void theCanonicalBodyReproducesMplsRecordHash() throws IOException {
        String text = fixtureText();

        assertThat(ProofRecordCanonicalJson.recordSha256(text)).isEqualTo(RECORD_SHA256);
        assertThat(ProofRecordCanonicalJson.body(text)).doesNotContain("record_sha256");
    }

    @ParameterizedTest
    @CsvSource({
            "REGULOG-fixture-escapes.json, 8f9cb56a949b340ae14a402359af541653265a5460755ce059ae5287de8012e1",
            "REGULOG-fixture-nested.json, d175783c03f961b58708519665f8ae90596f2e4a10e07a7a9873d593c264769a",
            "REGULOG-fixture-nonfinite.json, 0951bf991605a99af7415bf04a1e35271d7dddcabefce75bdad6f1daf0f03d89",
            "REGULOG-fixture-numbers.json, 13101e65d4c979ea9d1501e953f77e76e403b1a65ad2f3e482202b03d07fdcbd",
            "REGULOG-fixture-realistic.json, 864d1bd9a2c2a75ff6f76942a801509db602d5a0bc9a868597e854319a1ecc98",
            "REGULOG-fixture-unicode.json, d4933dad1797541d1ade01755d71426bceef8cdc23f158260ec6f9bb831c76c8",
    })
    void canonicalJsonMatchesRegulogsOwnRecordHashes(String file, String expectedSha256)
            throws IOException {
        assertThat(ProofRecordCanonicalJson.recordSha256(resource(FIXTURE_DIR + "/regulog-fixtures/" + file)))
                .isEqualTo(expectedSha256);
    }

    private static Path proofs(Path tmp, String recordText) throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("proofs"));
        Files.writeString(dir.resolve("MPL-fixture-interaction.json"), recordText,
                StandardCharsets.UTF_8);
        return dir;
    }

    /** Re-seals a record derived in a test: recompute the hash over the edited body and write it in. */
    private static String withComputedHash(String recordText) throws IOException {
        String sha256 = ProofRecordCanonicalJson.recordSha256(recordText);
        return recordText.replace(RECORD_SHA256, sha256);
    }

    private static Path chain(Path file, List<AuditEvent> events) throws IOException {
        HashChainAuditChain chain = new HashChainAuditChain();
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(file, StandardCharsets.UTF_8))) {
            for (AuditEvent event : events) {
                out.println(CHAIN_MAPPER.writeValueAsString(chain.append(event)));
            }
        }
        return file;
    }

    private static AuditEvent toolExecution(String eventId, String recordSha256) {
        return AuditEvent.builder()
                .eventId(eventId)
                .type(AuditEvent.EventType.TOOL_EXECUTION)
                .timestamp(Instant.parse("2026-12-29T12:00:01Z"))
                .correlationId("corr-mpl-1")
                .userId("agent:trader-ü")
                .agentId("agent:trader-ü")
                .operation("tool.call")
                .resource("place_order")
                .outcome(AuditEvent.Outcome.SUCCESS)
                .message("tool execution")
                .details(Map.of("record_sha256", recordSha256,
                        "argument_names", List.of("order")))
                .build();
    }

    private static AuditEvent llmCall(String eventId, String resource) {
        return AuditEvent.builder()
                .eventId(eventId)
                .type(AuditEvent.EventType.LLM_CALL)
                .timestamp(Instant.parse("2026-12-29T12:00:00Z"))
                .correlationId("corr-mpl-1")
                .userId("agent:trader-ü")
                .agentId("agent:trader-ü")
                .operation("llm.call")
                .resource(resource)
                .outcome(AuditEvent.Outcome.SUCCESS)
                .message("model call")
                .build();
    }

    private static String fixtureText() throws IOException {
        return resource(FIXTURE);
    }

    private static String resource(String path) throws IOException {
        try (InputStream in = RegulogProofImporterMplTest.class.getResourceAsStream(path)) {
            assertThat(in).as("test resource %s", path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
