package group.esploro.regulus.server;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import group.esploro.regulus.adk.plugins.AuditSink;
import group.esploro.regulus.adk.plugins.FileKillSwitchStore;
import group.esploro.regulus.adk.plugins.PolicyDecider;
import group.esploro.regulus.adk.plugins.RegulusKillSwitchPlugin;
import group.esploro.regulus.adk.plugins.RegulusPolicyPlugin;
import group.esploro.regulus.adk.plugins.RegulusPlugins;
import group.esploro.regulus.adk.plugins.RegulusDataResidencyPlugin;
import group.esploro.regulus.policy.language.PolicySet;
import group.esploro.regulus.policy.language.PolicySets;
import group.esploro.regulus.compliance.ComplianceProfile;
import group.esploro.regulus.compliance.ComplianceProfiles;
import group.esploro.regulus.observability.audit.integrity.HashChainAuditChain;
import group.esploro.regulus.observability.audit.integrity.SealedAuditEvent;
import picocli.CommandLine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ControlPlaneHttpServerTest {

    static final String TOKEN = "test-token";

    final List<Map<String, Object>> audit = Collections.synchronizedList(new ArrayList<>());
    final HttpClient client = HttpClient.newHttpClient();
    ControlPlaneHttpServer server;

    @BeforeEach
    void start() throws Exception {
        RegulusPlugins plugins = RegulusPlugins.builder(ComplianceProfiles.compose(List.of("uk-gdpr", "fca-sysc")))
                .auditSink(audit::add)
                .build();
        server = ControlPlaneHttpServer.of(plugins, 0, TOKEN);
        server.start();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    static final Map<String, Object> CONTEXT = Map.of(
            "app_name", "bank", "agent_name", "assistant", "tenant_id", "acme", "user_id", "u1",
            "session_id", "s1", "invocation_id", "inv-1", "purpose_code", "account-servicing",
            "region", "europe-west2");

    @Test
    void healthNeedsNoTokenAndListsTheControlsInOrder() throws Exception {
        HttpResponse<String> r = send("GET", "/v1/health", null, null);
        assertThat(r.statusCode()).isEqualTo(200);
        Map<String, Object> body = json(r);
        assertThat(body.get("status")).isEqualTo("ok");
        assertThat(body.get("controls")).isEqualTo(RegulusPlugins.ORDER);
    }

    @Test
    void everyOtherEndpointNeedsTheToken() throws Exception {
        assertThat(send("POST", "/v1/check", Map.of("phase", "run", "context", CONTEXT), null).statusCode())
                .isEqualTo(401);
        assertThat(send("POST", "/v1/check", Map.of("phase", "run", "context", CONTEXT), "wrong").statusCode())
                .isEqualTo(401);
        assertThat(send("GET", "/v1/kill-switch/global", null, null).statusCode()).isEqualTo(401);
    }

    @Test
    void aModelCallIsRedactedAndAuditedOnTheChain() throws Exception {
        Map<String, Object> r = check(Map.of("phase", "model", "context", CONTEXT, "target", "gemini-2.5-flash",
                "texts", List.of("My NINO is AB123456C, mail me at jo@example.com")));
        assertThat(r.get("decision")).isEqualTo("allow");
        assertThat(r.get("texts")).isEqualTo(List.of("My NINO is <NINO_1>, mail me at <EMAIL_1>"));
        assertThat(r.get("redactions")).isEqualTo(Map.of("NINO", 1, "EMAIL", 1));
        assertThat(((Map<?, ?>) r.get("audit")).containsKey("event_hash")).isTrue();
        assertThat(audit).anySatisfy(e -> assertThat(e.get("type")).isEqualTo("PRIVACY_REDACTION"));
    }
    @Test
    void allowedChecksAreAuditedWhenOptedInOverHttp() throws Exception {
        RegulusPlugins plugins = RegulusPlugins.builder(
                        ComplianceProfiles.compose(List.of("uk-gdpr", "fca-sysc")))
                .auditSink(audit::add)
                .auditAllows(true)
                .build();

        try (ControlPlaneHttpServer enabled = ControlPlaneHttpServer.of(plugins, 0, TOKEN)) {
            enabled.start();

            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + enabled.port() + "/v1/check"))
                    .POST(HttpRequest.BodyPublishers.ofString(
                            ControlPlaneHttpServer.JSON.writeValueAsString(
                                    Map.of("phase", "run", "context", CONTEXT))))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + TOKEN)
                    .build();

            HttpResponse<String> response = client.send(
                    request, HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(200);
            Map<String, Object> result = json(response);

            assertThat(result).containsEntry("decision", "allow");
            Map<?, ?> auditResult = (Map<?, ?>) result.get("audit");
            assertThat(auditResult.get("event_hash")).isNotNull();
            assertThat(audit).hasSize(1);
            assertThat(audit.get(0)).containsEntry("type", "ALLOWED");
            assertThat(((Map<?, ?>) result.get("audit")).get("event_hash"))
                    .isEqualTo(audit.get(0).get("event_hash"));
        }
    }

    @Test
    void theSameDecisionsAsTheJavaPlugins() throws Exception {
        Map<String, Object> noPurpose = new java.util.HashMap<>(CONTEXT);
        noPurpose.remove("purpose_code");
        Map<String, Object> r = check(Map.of("phase", "model", "context", noPurpose, "target", "gemini-2.5-flash",
                "texts", List.of("hi")));
        assertThat(r).containsEntry("decision", "block").containsEntry("control", "regulus-policy")
                .containsEntry("code", "missing_purpose");
        assertThat((String) r.get("message")).startsWith("Regulus blocked this call");

        Map<String, Object> abroad = new java.util.HashMap<>(CONTEXT);
        abroad.put("region", "us-central1");
        assertThat(check(Map.of("phase", "agent", "context", abroad, "target", "assistant")))
                .containsEntry("decision", "block").containsEntry("code", "residency_violation");

        Map<String, Object> expired = new java.util.HashMap<>(CONTEXT);
        expired.put("identity_expires_at", "1970-01-01T00:00:00Z");
        assertThat(check(Map.of("phase", "tool", "context", expired, "target", "getBalance")))
                .containsEntry("decision", "block").containsEntry("control", "regulus-identity-expiry");

        assertThat(check(Map.of("phase", "model", "context", CONTEXT, "target", "gemini-2.5-pro",
                "texts", List.of("hi"))))
                .as("REGULATED is above the STANDARD ceiling")
                .containsEntry("decision", "block").containsEntry("control", "regulus-model-risk");
    }

    @Test
    void theKillSwitchNeedsTwoOperatorsToLift() throws Exception {
        assertThat(json(send("POST", "/v1/kill-switch/tenant:acme/activate",
                Map.of("operator", "alice", "reason", "incident"), TOKEN))).containsEntry("active", true);
        assertThat(check(Map.of("phase", "run", "context", CONTEXT)))
                .containsEntry("decision", "halt").containsEntry("code", "kill_switch_active");

        assertThat(json(send("POST", "/v1/kill-switch/tenant:acme/deactivate", Map.of("operator", "alice"), TOKEN)))
                .containsEntry("active", true).containsEntry("pending_confirmation", true);
        assertThat(send("POST", "/v1/kill-switch/tenant:acme/confirm", Map.of("operator", "alice"), TOKEN)
                .statusCode()).as("the requester cannot confirm").isEqualTo(409);
        assertThat(json(send("POST", "/v1/kill-switch/tenant:acme/confirm", Map.of("operator", "bob"), TOKEN)))
                .containsEntry("active", false);
        assertThat(check(Map.of("phase", "run", "context", CONTEXT))).containsEntry("decision", "allow");
    }

    @Test
    void everyKillSwitchChangeIsSealedOnTheAuditChain() throws Exception {
        audit.clear();
        Map<String, Object> activated = json(send("POST", "/v1/kill-switch/tenant:acme/activate",
                Map.of("operator", "alice", "reason", "incident 42"), TOKEN));
        Map<String, Object> requested = json(send("POST", "/v1/kill-switch/tenant:acme/deactivate",
                Map.of("operator", "alice", "reason", "fixed"), TOKEN));
        HttpResponse<String> rejectedResponse = send("POST", "/v1/kill-switch/tenant:acme/confirm",
                Map.of("operator", "alice"), TOKEN);
        Map<String, Object> rejected = json(rejectedResponse);
        Map<String, Object> confirmed = json(send("POST", "/v1/kill-switch/tenant:acme/confirm",
                Map.of("operator", "bob"), TOKEN));

        assertThat(audit).extracting(e -> e.get("type")).containsExactly(
                "KILL_SWITCH_ACTIVATED", "KILL_SWITCH_DEACTIVATE_REQUESTED",
                "KILL_SWITCH_CONFIRM_REJECTED", "KILL_SWITCH_DEACTIVATED");
        assertThat(audit).extracting(e -> e.get("outcome"))
                .containsExactly("SUCCESS", "PARTIAL", "BLOCKED", "SUCCESS");
        assertThat(audit).extracting(e -> e.get("operation")).containsExactly(
                "kill_switch.activate", "kill_switch.deactivate", "kill_switch.confirm", "kill_switch.confirm");
        assertThat(audit).extracting(e -> e.get("resource")).containsOnly("tenant:acme");

        assertThat(details(0)).containsEntry("scope", "tenant:acme").containsEntry("operator", "alice")
                .containsEntry("reason", "incident 42").containsEntry("caller", "shared_bearer_token");
        assertThat(details(1)).containsEntry("operator", "alice").containsEntry("reason", "fixed");
        assertThat(details(2)).containsEntry("operator", "alice").doesNotContainKey("reason");
        assertThat(audit.get(2).get("message")).asString().isNotBlank();
        assertThat(details(3)).containsEntry("operator", "bob").containsEntry("caller", "shared_bearer_token");
        assertThat(audit).allSatisfy(e -> assertThat(String.valueOf(e)).doesNotContain(TOKEN));

        assertThat(rejectedResponse.statusCode()).isEqualTo(409);
        assertThat(rejected).containsEntry("error", "conflict").containsKey("message");
        assertThat(requested).containsEntry("active", true).containsEntry("pending_confirmation", true);
        assertThat(confirmed).containsEntry("active", false).doesNotContainKey("pending_confirmation");
        List<Map<String, Object>> responses = List.of(activated, requested, rejected, confirmed);
        for (int i = 0; i < responses.size(); i++) {
            Map<?, ?> ref = (Map<?, ?>) responses.get(i).get("audit");
            assertThat(ref.get("event_hash")).as("response %d names its sealed event", i)
                    .isEqualTo(audit.get(i).get("event_hash"));
            assertThat(((Number) ref.get("chain_index")).longValue())
                    .isEqualTo(((Number) audit.get(i).get("chain_index")).longValue());
        }
    }

    @Test
    void killSwitchEventsInAJsonlFileVerifyAsOneChain(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("audit.jsonl");
        AuditSink sink = AuditSink.jsonl(file);
        server.close();
        server = ControlPlaneHttpServer.of(RegulusPlugins.builder(ComplianceProfiles.byId("uk-gdpr"))
                .auditSink(sink).build(), 0, TOKEN);
        server.start();

        send("POST", "/v1/kill-switch/global/activate", Map.of("operator", "alice", "reason", "incident"), TOKEN);
        send("POST", "/v1/kill-switch/global/deactivate", Map.of("operator", "alice"), TOKEN);
        send("POST", "/v1/kill-switch/global/confirm", Map.of("operator", "alice"), TOKEN);
        send("POST", "/v1/kill-switch/global/confirm", Map.of("operator", "bob"), TOKEN);

        ObjectMapper mapper = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .addModule(new Jdk8Module())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();
        List<SealedAuditEvent> chain = new ArrayList<>();
        for (String line : Files.readAllLines(file)) {
            if (!line.isBlank()) chain.add(mapper.readValue(line, SealedAuditEvent.class));
        }
        assertThat(chain).extracting(e -> e.event().type().name()).containsExactly(
                "KILL_SWITCH_ACTIVATED", "KILL_SWITCH_DEACTIVATE_REQUESTED",
                "KILL_SWITCH_CONFIRM_REJECTED", "KILL_SWITCH_DEACTIVATED");
        // The check `regulus audit verify` runs on the file.
        assertThat(new HashChainAuditChain().firstFailure(chain)).isEmpty();
        ((AutoCloseable) sink).close();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> details(int index) {
        return (Map<String, Object>) audit.get(index).get("details");
    }

    @Test
    void anActiveKillSwitchSurvivesARestartWithAFileStore(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("kill-switch.json");
        restartWith(file);
        assertThat(json(send("GET", "/v1/kill-switch/app:desk", null, TOKEN))).containsEntry("active", false);
        assertThat(json(send("POST", "/v1/kill-switch/app:desk/activate",
                Map.of("operator", "alice", "reason", "incident"), TOKEN))).containsEntry("active", true);

        restartWith(file);
        assertThat(json(send("GET", "/v1/kill-switch/app:desk", null, TOKEN))).containsEntry("active", true);
        assertThat(json(send("POST", "/v1/kill-switch/app:desk/deactivate", Map.of("operator", "alice"), TOKEN)))
                .containsEntry("active", true).containsEntry("pending_confirmation", true);

        restartWith(file);
        assertThat(json(send("GET", "/v1/kill-switch/app:desk", null, TOKEN)))
                .as("a pending request does not lift the switch").containsEntry("active", true);
        assertThat(send("POST", "/v1/kill-switch/app:desk/confirm", Map.of("operator", "alice"), TOKEN).statusCode())
                .as("the requester is remembered across the restart").isEqualTo(409);
        assertThat(json(send("POST", "/v1/kill-switch/app:desk/confirm", Map.of("operator", "bob"), TOKEN)))
                .containsEntry("active", false);

        restartWith(file);
        assertThat(json(send("GET", "/v1/kill-switch/app:desk", null, TOKEN))).containsEntry("active", false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Global", "global%20", "tenant-acme", "tenant:", "TENANT:acme", "app:%20",
            "app:%20desk", "agent:helper%20", "region:eu", ":acme", "%20"})
    void aKillSwitchScopeNoCallCanMatchIsRefusedAndNotRecorded(String scope) throws Exception {
        String decoded = URLDecoder.decode(scope, StandardCharsets.UTF_8);
        int recorded = audit.size();

        for (String action : List.of("", "/activate", "/deactivate", "/confirm")) {
            HttpResponse<String> r = action.isEmpty()
                    ? send("GET", "/v1/kill-switch/" + scope, null, TOKEN)
                    : send("POST", "/v1/kill-switch/" + scope + action,
                            Map.of("operator", "alice", "reason", "incident"), TOKEN);

            assertThat(r.statusCode()).as(action).isEqualTo(400);
            assertThat(json(r)).containsEntry("error", "bad_request");
            assertThat((String) json(r).get("message")).contains("'" + decoded + "'",
                    "global", "app:<app_name>", "tenant:<tenant_id>", "agent:<agent_name>");
            assertThat(audit).as("nothing is recorded for %s", action).hasSize(recorded);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"global", "app:bank", "tenant:acme", "agent:assistant", "agent%3Aassistant"})
    void anAcceptedKillSwitchScopeBlocksTheNextCheck(String scope) throws Exception {
        assertThat(send("POST", "/v1/kill-switch/" + scope + "/activate",
                Map.of("operator", "alice", "reason", "incident"), TOKEN).statusCode()).isEqualTo(200);

        assertThat(check(Map.of("phase", "run", "context", CONTEXT)))
                .containsEntry("decision", "halt").containsEntry("code", "kill_switch_active");
    }

    /** Stops the running server and starts a new one over a fresh store opened from {@code file}. */
    private void restartWith(Path file) throws Exception {
        server.close();
        RegulusPlugins plugins = RegulusPlugins.builder(ComplianceProfiles.byId("uk-gdpr"))
                .auditSink(audit::add)
                .killSwitch(RegulusKillSwitchPlugin.withStore(FileKillSwitchStore.open(file)))
                .build();
        server = ControlPlaneHttpServer.of(plugins, 0, TOKEN);
        server.start();
    }

    @Test
    void theKillSwitchCannotBeChangedWithoutAToken() throws Exception {
        RegulusPlugins plugins = RegulusPlugins.builder(ComplianceProfiles.byId("uk-gdpr")).auditSink(e -> {}).build();
        try (ControlPlaneHttpServer open = ControlPlaneHttpServer.of(plugins, 0, null)) {
            open.start();
            HttpResponse<String> r = client.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + open.port() + "/v1/kill-switch/global/activate"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"operator\":\"mallory\"}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(r.statusCode()).isEqualTo(403);
        }
    }

    @Test
    void actionsAreAppendedToTheSameChain() throws Exception {
        Map<String, Object> first = json(send("POST", "/v1/audit/events", Map.of("context", CONTEXT,
                "type", "agent_invocation", "operation", "agent.start", "resource", "assistant"), TOKEN));
        Map<String, Object> second = json(send("POST", "/v1/audit/events", Map.of("context", CONTEXT,
                "type", "llm_call", "operation", "model.call", "resource", "gemini-2.5-flash"), TOKEN));
        assertThat(((Number) second.get("chain_index")).longValue())
                .isEqualTo(((Number) first.get("chain_index")).longValue() + 1);
        assertThat(second.get("prev_event_hash")).isEqualTo(first.get("event_hash"));
    }

    @Test
    void badInputIsA400NotAnAllow() throws Exception {
        assertThat(send("POST", "/v1/check", Map.of("phase", "teleport", "context", CONTEXT), TOKEN).statusCode())
                .isEqualTo(400);
        assertThat(sendRaw("POST", "/v1/check", "{not json", TOKEN).statusCode()).isEqualTo(400);
        assertThat(send("GET", "/v1/check", null, TOKEN).statusCode()).isEqualTo(400);
        assertThat(send("GET", "/v1/nope", null, TOKEN).statusCode()).isEqualTo(404);
    }

    @Test
    void theOpenApiDocumentDescribesTheRoutesTheServerHas() throws Exception {
        HttpResponse<String> r = send("GET", "/v1/openapi.yaml", null, null);
        assertThat(r.statusCode()).isEqualTo(200);
        Map<String, Object> doc = new Yaml().load(r.body());
        @SuppressWarnings("unchecked")
        Map<String, Object> paths = (Map<String, Object>) doc.get("paths");
        assertThat(paths.keySet()).containsExactlyInAnyOrder("/v1/health", "/v1/openapi.yaml", "/v1/check",
                "/v1/audit/events", "/v1/kill-switch/{scope}", "/v1/kill-switch/{scope}/activate",
                "/v1/kill-switch/{scope}/deactivate", "/v1/kill-switch/{scope}/confirm");
        try (InputStream in = getClass().getResourceAsStream("/openapi.yaml")) {
            assertThat(new String(in.readAllBytes())).isEqualTo(r.body());
        }
    }

    // ── helpers ──

    @Test
    void aRuleFromAPolicyFileChangesTheCheckResult(@TempDir Path tempDir) throws Exception {
        assertThat(check(Map.of("phase", "tool", "context", CONTEXT, "target", "wire_transfer")))
                .as("the profiles alone allow the tool")
                .containsEntry("decision", "allow");

        Path policy = tempDir.resolve("payments.yaml");
        Files.writeString(policy, """
                apiVersion: regulus.esploro.io/v1
                kind: PolicySet
                metadata:
                  id: acme-payments
                  version: "1"
                spec:
                  rules:
                    - id: acme-no-wire-transfers
                      clause: "Acme payments policy 4.2"
                      when:
                        target:
                          kind: tool
                          id: wire_transfer
                      then:
                        effect: block
                        code: wire_transfer_blocked
                        reason: Agents may not send wire transfers
                """);
        RegulusServer.Serve serve = new RegulusServer.Serve();
        Path auditFile = tempDir.resolve("audit.jsonl");
        new CommandLine(serve).parseArgs("--profiles", "uk-gdpr,fca-sysc", "--policy", policy.toString(),
                "--audit-file", auditFile.toString());
        ComplianceProfile profile = ComplianceProfiles.compose(serve.profiles);
        RegulusServer.Serve.LoadedPolicies policies = RegulusServer.Serve.loadPolicies(serve.policyPaths);
        RegulusPlugins plugins = serve.buildPlugins(profile,
                RegulusDataResidencyPlugin.fromPolicy(profile.residency()), List.of(), null, policies);
        server.close();
        server = ControlPlaneHttpServer.of(plugins, 0, TOKEN);
        server.start();

        assertThat(check(Map.of("phase", "tool", "context", CONTEXT, "target", "wire_transfer")))
                .containsEntry("decision", "block")
                .containsEntry("control", "regulus-policy")
                .containsEntry("code", "wire_transfer_blocked")
                .containsEntry("clause", "Acme payments policy 4.2");
        assertThat(Files.readAllLines(auditFile))
                .as("the audited block names the policy files that made it")
                .filteredOn(line -> line.contains("wire_transfer_blocked"))
                .singleElement(org.assertj.core.api.InstanceOfAssertFactories.STRING)
                .contains("\"policy_digest\":\"" + policies.digest() + "\"");
        assertThat(check(Map.of("phase", "tool", "context", CONTEXT, "target", "getBalance")))
                .containsEntry("decision", "allow");

        Map<String, Object> noPurpose = new java.util.HashMap<>(CONTEXT);
        noPurpose.remove("purpose_code");
        assertThat(check(Map.of("phase", "tool", "context", noPurpose, "target", "getBalance")))
                .as("the built-in rules still apply after the custom ones")
                .containsEntry("decision", "block")
                .containsEntry("code", "missing_purpose");
    }

    @Test
    void aNonAdkServicePolicyChecksThreeVoicegateActions(@TempDir Path tempDir) throws Exception {
        Path policy = examplePolicyFile();
        RegulusServer.Serve serve = new RegulusServer.Serve();
        Path auditFile = tempDir.resolve("audit.jsonl");
        new CommandLine(serve).parseArgs("--profiles", "uk-gdpr,fca-sysc",
                "--policy", policy.toString(), "--audit-allows", "--audit-file", auditFile.toString());
        ComplianceProfile profile = ComplianceProfiles.compose(serve.profiles);
        RegulusServer.Serve.LoadedPolicies policies = RegulusServer.Serve.loadPolicies(serve.policyPaths);
        RegulusPlugins plugins = serve.buildPlugins(profile,
                RegulusDataResidencyPlugin.fromPolicy(profile.residency()), List.of(), null, policies);
        server.close();
        server = ControlPlaneHttpServer.of(plugins, 0, TOKEN);
        server.start();
        audit.clear();

        Map<String, Object> service = new java.util.HashMap<>(Map.of(
                "app_name", "voicegate", "agent_name", "voicegate-service",
                "tenant_id", "acme-uk", "user_id", "desk-operator",
                "session_id", "voicegate-req-1", "invocation_id", "voicegate-inv-1",
                "purpose_code", "COMPLAINT_INVESTIGATION", "region", "europe-west2"));

        Map<String, Object> deleteJob = check(Map.of("phase", "tool", "context", service,
                "target", "voicegate.delete_job"));
        assertThat(deleteJob).containsEntry("decision", "require_confirmation")
                .containsEntry("code", "voicegate_delete_job_confirmation")
                .containsEntry("clause", "voicegate.retention.control.3");

        Map<String, Object> readTranscript = check(Map.of("phase", "tool", "context", service,
                "target", "voicegate.read_transcript"));
        assertThat(readTranscript).containsEntry("decision", "allow")
                .doesNotContainKey("code")
                .doesNotContainKey("clause");

        Map<String, Object> exportBundle = check(Map.of("phase", "tool", "context", service,
                "target", "voicegate.export_bundle",
                "attributes", Map.of("reviewer", "true")));
        assertThat(exportBundle).containsEntry("decision", "block")
                .containsEntry("code", "reviewer_required")
                .containsEntry("clause", "FCA SYSC 3.2.6R");

        ObjectMapper mapper = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .addModule(new Jdk8Module())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();
        List<SealedAuditEvent> chain = new ArrayList<>();
        for (String line : Files.readAllLines(auditFile)) {
            if (!line.isBlank()) chain.add(mapper.readValue(line, SealedAuditEvent.class));
        }
        assertThat(chain).hasSize(3);
        assertThat(new HashChainAuditChain().firstFailure(chain)).isEmpty();
        List<String> hashes = chain.stream().map(SealedAuditEvent::eventHash).toList();
        for (Map<String, Object> result : List.of(deleteJob, readTranscript, exportBundle)) {
            assertThat(((Map<?, ?>) result.get("audit")).get("event_hash"))
                    .asString().isIn(hashes);
        }
        assertThat(chain.get(0).event().details()).containsEntry("phase", "tool")
                .containsEntry("code", "voicegate_delete_job_confirmation")
                .containsEntry("clause", "voicegate.retention.control.3");
        assertThat(chain.get(0).event().resource()).isEqualTo("voicegate.delete_job");
        assertThat(chain.get(1).event().details()).containsEntry("decision", "allow")
                .doesNotContainKey("code");
        assertThat(chain.get(2).event().resource()).isEqualTo("voicegate.export_bundle");
        assertThat(chain.get(2).event().details()).containsEntry("code", "reviewer_required");
        assertThat(chain).allSatisfy(e -> {
            assertThat(e.event().details()).doesNotContainKey("reviewer");
            assertThat(e.event().metadata()).containsEntry("app", "voicegate")
                    .containsEntry("tenant_id", "acme-uk");
            assertThat(e.event().correlationId()).isEqualTo("voicegate-inv-1");
            assertThat(e.event().agentId()).isEqualTo("voicegate-service");
        });
    }

    /** Finds the checked-in example policy from the Gradle module working directory. */
    private static Path examplePolicyFile() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve("examples/non-adk-service/voicegate-policy.yaml");
            if (Files.isRegularFile(candidate)) return candidate;
            dir = dir.getParent();
        }
        throw new IllegalStateException("examples/non-adk-service/voicegate-policy.yaml not found");
    }

    @Test
    void aToolCallPassesArgsToNumericPolicyConditions() throws Exception {
        ComplianceProfile profile = ComplianceProfiles.compose(List.of("uk-gdpr", "fca-sysc"));
        PolicySet policySet = PolicySets.parse("""
                apiVersion: regulus.esploro.io/v1
                kind: PolicySet
                metadata:
                  id: payments
                  version: "1"
                spec:
                  rules:
                    - id: confirm-large-payment
                      clause: "internal payment controls"
                      when:
                        target:
                          kind: tool
                          id: payment
                        args:
                          amount: { gt: 10000 }
                      then:
                        effect: require_confirmation
                        code: large_payment
                        reason: Payments above 10000 need human confirmation.
                """);
        RegulusPlugins plugins = RegulusPlugins.builder(profile)
                .policy(RegulusPolicyPlugin.withDecider(profile, PolicyDecider.fromPolicySet(policySet)))
                .auditSink(audit::add)
                .build();
        server.close();
        server = ControlPlaneHttpServer.of(plugins, 0, TOKEN);
        server.start();

        assertThat(check(Map.of("phase", "tool", "context", CONTEXT, "target", "payment",
                "args", Map.of("amount", 15000))))
                .as("a numeric condition sees the tool arguments")
                .containsEntry("decision", "require_confirmation")
                .containsEntry("code", "large_payment");

        assertThat(check(Map.of("phase", "tool", "context", CONTEXT, "target", "payment",
                "args", Map.of("amount", 500))))
                .as("a value below the bound does not match the rule")
                .containsEntry("decision", "allow");

        assertThat(check(Map.of("phase", "tool", "context", CONTEXT, "target", "payment",
                "args", Map.of("amount", "fifteen thousand"))))
                .as("a non-numeric argument fails closed")
                .containsEntry("decision", "block")
                .containsEntry("code", "numeric_condition_invalid");

        assertThat(check(Map.of("phase", "tool", "context", CONTEXT, "target", "payment")))
                .as("a missing argument for a numeric condition fails closed")
                .containsEntry("decision", "block")
                .containsEntry("code", "numeric_condition_invalid");

        assertThat(audit).allSatisfy(e -> {
            assertThat(e.get("message")).asString().doesNotContain("fifteen thousand");
            assertThat(e.get("details")).asString().doesNotContain("fifteen thousand");
        });
    }

    Map<String, Object> check(Map<String, Object> body) throws Exception {
        HttpResponse<String> r = send("POST", "/v1/check", body, TOKEN);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return json(r);
    }

    HttpResponse<String> send(String method, String path, Object body, String token) throws Exception {
        return sendRaw(method, path, body == null ? null : ControlPlaneHttpServer.JSON.writeValueAsString(body), token);
    }

    HttpResponse<String> sendRaw(String method, String path, String body, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        if (token != null) b.header("Authorization", "Bearer " + token);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static Map<String, Object> json(HttpResponse<String> r) throws Exception {
        return ControlPlaneHttpServer.JSON.readValue(r.body(), new TypeReference<>() {});
    }


    /** Restarts the server with a hook that decides which operators may change the kill switch. */
    private void restartWithOperators(java.util.function.BiPredicate<String, String> allowed) throws Exception {
        server.close();
        RegulusPlugins plugins = RegulusPlugins.builder(ComplianceProfiles.byId("uk-gdpr"))
                .auditSink(audit::add)
                .killSwitchOperators(allowed)
                .build();
        server = ControlPlaneHttpServer.of(plugins, 0, TOKEN);
        server.start();
        audit.clear();
    }

    @Test
    void anOperatorTheHookRefusesGetsA403WithoutBeingNamedAndNothingChanges() throws Exception {
        restartWithOperators((operator, scope) -> !operator.equals("mallory-9f3"));

        HttpResponse<String> refused = send("POST", "/v1/kill-switch/tenant:acme/activate",
                Map.of("operator", "mallory-9f3", "reason", "incident 42"), TOKEN);

        assertThat(refused.statusCode()).isEqualTo(403);
        Map<String, Object> body = json(refused);
        assertThat(body).containsEntry("error", "forbidden").containsKey("message").containsKey("audit");
        assertThat(refused.body()).as("the response does not echo the operator").doesNotContain("mallory-9f3");

        assertThat(audit).extracting(e -> e.get("type")).containsExactly("KILL_SWITCH_UNAUTHORISED");
        assertThat(audit).extracting(e -> e.get("outcome")).containsExactly("BLOCKED");
        assertThat(details(0)).containsEntry("scope", "tenant:acme").containsEntry("operator", "mallory-9f3")
                .containsEntry("caller", "shared_bearer_token");
        Map<?, ?> ref = (Map<?, ?>) body.get("audit");
        assertThat(ref.get("event_hash")).isEqualTo(audit.get(0).get("event_hash"));

        assertThat(json(sendRaw("GET", "/v1/kill-switch/tenant:acme", null, TOKEN)))
                .containsEntry("active", false);
        assertThat(send("POST", "/v1/kill-switch/tenant:acme/activate",
                Map.of("operator", "alice", "reason", "incident 42"), TOKEN).statusCode()).isEqualTo(200);
    }

    @Test
    void aRefusedDeactivationOrConfirmationIsAlsoA403AndTheSwitchStaysOn() throws Exception {
        restartWithOperators((operator, scope) -> !operator.equals("mallory"));
        assertThat(send("POST", "/v1/kill-switch/tenant:acme/activate",
                Map.of("operator", "alice", "reason", "incident 42"), TOKEN).statusCode()).isEqualTo(200);

        assertThat(send("POST", "/v1/kill-switch/tenant:acme/deactivate",
                Map.of("operator", "mallory", "reason", "fixed"), TOKEN).statusCode()).isEqualTo(403);
        assertThat(send("POST", "/v1/kill-switch/tenant:acme/deactivate",
                Map.of("operator", "alice", "reason", "fixed"), TOKEN).statusCode()).isEqualTo(200);
        assertThat(send("POST", "/v1/kill-switch/tenant:acme/confirm",
                Map.of("operator", "mallory"), TOKEN).statusCode()).isEqualTo(403);

        assertThat(json(sendRaw("GET", "/v1/kill-switch/tenant:acme", null, TOKEN)))
                .containsEntry("active", true);
        assertThat(audit).extracting(e -> e.get("type")).containsExactly(
                "KILL_SWITCH_ACTIVATED", "KILL_SWITCH_UNAUTHORISED",
                "KILL_SWITCH_DEACTIVATE_REQUESTED", "KILL_SWITCH_UNAUTHORISED");
    }
}
