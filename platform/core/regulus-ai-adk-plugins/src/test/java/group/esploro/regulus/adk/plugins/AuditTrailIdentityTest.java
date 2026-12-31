package group.esploro.regulus.adk.plugins;

import group.esploro.regulus.identity.Principal.PrincipalType;
import group.esploro.regulus.observability.audit.AuditEvent;
import group.esploro.regulus.observability.audit.integrity.HashChainAuditChain;
import group.esploro.regulus.observability.audit.integrity.SealedAuditEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** The authenticating identity adapter and principal type on audit events (#142). */
class AuditTrailIdentityTest {

    /** A chain written before #142, so none of its events carries the new metadata keys. */
    private static final Path PRE_142_CHAIN = Path.of("../../../examples/audit-chain/chain.jsonl");

    @TempDir
    Path dir;

    @Test
    void aHumanPrincipalIsRecordedWithItsAdapter() {
        AuditTrail trail = new AuditTrail(event -> { });

        var sealed = trail.recordDecision("uk-gdpr", caller("oidc", PrincipalType.HUMAN),
                "tool", "wire_transfer", block(), Map.of());

        assertThat(sealed.event().metadata())
                .containsEntry("identity_adapter", "oidc")
                .containsEntry("principal_type", "HUMAN")
                .containsEntry("tenant_id", "acme");
    }

    @Test
    void aServicePrincipalIsRecordedWithItsAdapter() {
        AuditTrail trail = new AuditTrail(event -> { });

        var sealed = trail.recordAction(caller("mtls", PrincipalType.SERVICE), AuditEvent.EventType.TOOL_EXECUTION,
                "tool.call", "wire_transfer", AuditEvent.Outcome.SUCCESS, "Tool ran", Map.of());

        assertThat(sealed.event().metadata())
                .containsEntry("identity_adapter", "mtls")
                .containsEntry("principal_type", "SERVICE");
    }

    @Test
    void withoutAnIdentityTheKeysAreAbsent() {
        AuditTrail trail = new AuditTrail(event -> { });
        CallContext noIdentity = RegulusState.read(Map.of(RegulusState.TENANT_ID, "acme")).build();

        var sealed = trail.recordDecision("uk-gdpr", noIdentity, "tool", "wire_transfer", block(), Map.of());

        assertThat(sealed.event().metadata())
                .containsEntry("tenant_id", "acme")
                .doesNotContainKeys("identity_adapter", "principal_type");
    }

    @Test
    void theIdentityIsAvailableToPolicyRules() {
        var policy = caller("oidc", PrincipalType.HUMAN).toPolicyContext("tool", "wire_transfer");

        assertThat(policy.getAttributes())
                .containsEntry("regulus.identity.adapter", "oidc")
                .containsEntry("regulus.principal_type", "HUMAN");
        // The names a policy file uses: when.claims.identity.adapter and when.claims.principal_type.
        assertThat(PolicyContexts.toInput(policy).claims())
                .containsEntry("identity.adapter", Set.of("oidc"))
                .containsEntry("principal_type", Set.of("HUMAN"));
    }

    @Test
    void principalTypeIsNormalisedAndAnUnknownValueIsLeftOut() {
        assertThat(RegulusState.read(Map.of(RegulusState.PRINCIPAL_TYPE, "service")).build().principalType())
                .isEqualTo("SERVICE");
        assertThat(CallContext.builder().principalType(" Agent ").build().principalType()).isEqualTo("AGENT");

        CallContext typo = RegulusState.read(Map.of(
                        RegulusState.IDENTITY_ADAPTER, "oidc",
                        RegulusState.PRINCIPAL_TYPE, "HUMNA"))
                .build();
        assertThat(typo.principalType()).isNull();

        var sealed = new AuditTrail(event -> { }).recordDecision("uk-gdpr", typo,
                "tool", "wire_transfer", block(), Map.of());
        assertThat(sealed.event().metadata())
                .containsEntry("identity_adapter", "oidc")
                .doesNotContainKey("principal_type");
        assertThat(typo.toPolicyContext("tool", "wire_transfer").getAttributes())
                .doesNotContainKey("regulus.principal_type");
    }

    @Test
    void eventsWithAnIdentityStillVerify() {
        AuditTrail trail = new AuditTrail(event -> { });
        var human = trail.recordDecision("uk-gdpr", caller("oidc", PrincipalType.HUMAN),
                "tool", "wire_transfer", block(), Map.of());
        var service = trail.recordDecision("uk-gdpr", caller("mtls", PrincipalType.SERVICE),
                "model", "gemini", block(), Map.of());

        assertThat(trail.verify(List.of(human, service))).isTrue();
    }

    @Test
    void anOldFormatChainStillVerifiesAndCanBeContinued() throws Exception {
        Path file = Files.copy(PRE_142_CHAIN, dir.resolve("audit.jsonl"));
        List<SealedAuditEvent> old = readChain(file);
        assertThat(old).isNotEmpty().allSatisfy(sealed -> assertThat(sealed.event().metadata())
                .doesNotContainKeys("identity_adapter", "principal_type"));
        assertThat(new HashChainAuditChain().firstFailure(old)).isEmpty();

        AuditSink sink = AuditSink.jsonl(file);
        new AuditTrail(sink).recordDecision("uk-gdpr", caller("oidc", PrincipalType.HUMAN),
                "tool", "wire_transfer", block(), Map.of());
        ((AutoCloseable) sink).close();

        List<SealedAuditEvent> mixed = readChain(file);
        assertThat(mixed).hasSize(old.size() + 1);
        assertThat(mixed.get(mixed.size() - 1).event().metadata())
                .containsEntry("identity_adapter", "oidc")
                .containsEntry("principal_type", "HUMAN");
        // Old records without the keys and new records with them verify as one chain.
        assertThat(new HashChainAuditChain().firstFailure(mixed)).isEmpty();
    }

    private static CallContext caller(String adapter, PrincipalType type) {
        return RegulusState.read(Map.of(
                        RegulusState.TENANT_ID, "acme",
                        RegulusState.IDENTITY_ADAPTER, adapter,
                        RegulusState.PRINCIPAL_TYPE, type.name()))
                .build();
    }

    private static ControlDecision block() {
        return ControlDecision.block("regulus-policy", "blocked", "Not allowed", "Clause 1");
    }

    private static List<SealedAuditEvent> readChain(Path file) throws IOException {
        List<SealedAuditEvent> chain = new ArrayList<>();
        for (String line : Files.readAllLines(file)) {
            if (!line.isBlank()) {
                chain.add(JsonlAuditSink.MAPPER.readValue(line, SealedAuditEvent.class));
            }
        }
        return chain;
    }
}