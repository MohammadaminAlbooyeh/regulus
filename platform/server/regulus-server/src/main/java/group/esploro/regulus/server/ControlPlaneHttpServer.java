package group.esploro.regulus.server;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import group.esploro.regulus.adk.plugins.CallContext;
import group.esploro.regulus.adk.plugins.ControlDecision;
import group.esploro.regulus.adk.plugins.KillSwitchStore;
import group.esploro.regulus.adk.plugins.RegulusControlPlane;
import group.esploro.regulus.adk.plugins.RegulusControlPlane.CheckResult;
import group.esploro.regulus.adk.plugins.RegulusControlPlane.Confirmation;
import group.esploro.regulus.adk.plugins.RegulusControlPlane.Phase;
import group.esploro.regulus.adk.plugins.RegulusPlugins;
import group.esploro.regulus.observability.audit.AuditEvent;
import group.esploro.regulus.observability.audit.integrity.SealedAuditEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Serves a {@link RegulusControlPlane} over HTTP/JSON, as described in {@code openapi.yaml}.
 *
 * <p>Binds to loopback by default: it is meant to run next to the agent, as a sidecar or a local
 * process. With a token configured every request needs {@code Authorization: Bearer <token>};
 * the kill-switch endpoints that change state are refused unless a token is configured.
 */
public final class ControlPlaneHttpServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ControlPlaneHttpServer.class);
    static final int MAX_BODY_BYTES = 1 << 20;
    private static final List<String> NAMED_KILL_SWITCH_SCOPES = List.of("app", "tenant", "agent");

    static final ObjectMapper JSON = JsonMapper.builder()
            .addModule(new JavaTimeModule())
            .addModule(new Jdk8Module())
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .serializationInclusion(JsonInclude.Include.NON_NULL)
            .build();

    private final RegulusControlPlane plane;
    private final String token;
    private final String version;
    private final HttpServer http;

    public ControlPlaneHttpServer(RegulusControlPlane plane, String host, int port, String token, String version)
            throws IOException {
        this.plane = plane;
        this.token = token == null || token.isBlank() ? null : token;
        this.version = version;
        this.http = HttpServer.create(new InetSocketAddress(host, port), 0);
        this.http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        this.http.createContext("/", this::handle);
    }

    public void start() {
        http.start();
    }

    public int port() {
        return http.getAddress().getPort();
    }

    @Override
    public void close() {
        http.stop(0);
    }

    // ── Wire types (snake_case JSON) ─────────────────────────────────────────

    record ContextDto(String appName, String agentName, String tenantId, String userId, String sessionId,
                      String invocationId, String purposeCode, String subjectId, String region,
                      Instant identityExpiresAt, Map<String, String> attributes) {
        CallContext toCallContext() {
            return CallContext.builder().appName(appName).agentName(agentName).tenantId(tenantId).userId(userId)
                    .sessionId(sessionId).invocationId(invocationId).purposeCode(purposeCode).subjectId(subjectId)
                    .region(region).identityExpiresAt(identityExpiresAt).attributes(attributes).build();
        }
    }

    record CheckRequest(String phase, ContextDto context, String target, List<String> texts, String confirmation,
                        Map<String, Object> args) {}

    record AuditRef(long chainIndex, String eventHash, String prevEventHash) {
        static AuditRef of(SealedAuditEvent e) {
            return e == null ? null : new AuditRef(e.chainIndex(), e.eventHash(), e.previousEventHash());
        }
    }

    record CheckResponse(String decision, String control, String code, String reason, String clause, String message,
                         List<String> texts, Map<String, Integer> redactions, AuditRef audit) {}

    record AuditRequest(ContextDto context, String type, String operation, String resource, String outcome,
                        String message, Map<String, Object> details) {}

    record KillSwitchRequest(String operator, String reason) {}

    record ErrorResponse(String error, String message) {}

    record KillSwitchResponse(String scope, boolean active, Boolean pendingConfirmation, AuditRef audit) {}

    record KillSwitchRejection(String error, String message, AuditRef audit) {}

    /**
     * How a kill-switch caller is recorded on the audit chain. The server has one shared token,
     * so this is a label, not an identity; #142 will replace it with the authenticated principal.
     */
    static final String KILL_SWITCH_CALLER = "shared_bearer_token";

    // ── Routing ──────────────────────────────────────────────────────────────

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getRawPath();
            String method = ex.getRequestMethod();
            if (!path.equals("/v1/health") && !path.equals("/v1/openapi.yaml") && !authorised(ex)) {
                send(ex, 401, new ErrorResponse("unauthorized", "Missing or wrong bearer token"));
                return;
            }
            try {
                route(ex, method, path);
            } catch (BadRequest e) {
                send(ex, 400, new ErrorResponse("bad_request", e.getMessage()));
            } catch (com.fasterxml.jackson.core.JacksonException e) {
                send(ex, 400, new ErrorResponse("bad_request", "Malformed JSON: " + e.getOriginalMessage()));
            } catch (RuntimeException e) {
                // Includes audit-sink failures: report 503 so adapters fail closed.
                log.error("Control plane request failed: {} {}", method, path, e);
                send(ex, 503, new ErrorResponse("unavailable", e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
        }
    }

    private void route(HttpExchange ex, String method, String path) throws IOException {
        if (path.equals("/v1/health")) {
            requireMethod(method, "GET");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "ok");
            body.put("version", version);
            body.put("profile", plane.plugins().profile().id());
            body.put("controls", plane.plugins().asList().stream().map(p -> p.getName()).toList());
            send(ex, 200, body);
        } else if (path.equals("/v1/openapi.yaml")) {
            requireMethod(method, "GET");
            try (InputStream in = getClass().getResourceAsStream("/openapi.yaml")) {
                byte[] bytes = in.readAllBytes();
                ex.getResponseHeaders().set("Content-Type", "application/yaml");
                ex.sendResponseHeaders(200, bytes.length);
                ex.getResponseBody().write(bytes);
            }
        } else if (path.equals("/v1/check")) {
            requireMethod(method, "POST");
            send(ex, 200, check(read(ex, CheckRequest.class)));
        } else if (path.equals("/v1/audit/events")) {
            requireMethod(method, "POST");
            send(ex, 200, audit(read(ex, AuditRequest.class)));
        } else if (path.startsWith("/v1/kill-switch/")) {
            killSwitch(ex, method, path.substring("/v1/kill-switch/".length()));
        } else {
            send(ex, 404, new ErrorResponse("not_found", "No route for " + path));
        }
    }

    CheckResponse check(CheckRequest req) {
        if (req == null || req.phase() == null) throw new BadRequest("phase is required");
        Phase phase;
        try {
            phase = Phase.valueOf(req.phase().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BadRequest("phase must be one of run, agent, model, tool, model_output");
        }
        Confirmation confirmation = Confirmation.NONE;
        if (req.confirmation() != null) {
            try {
                confirmation = Confirmation.valueOf(req.confirmation().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new BadRequest("confirmation must be one of none, confirmed, declined");
            }
        }
        CallContext ctx = req.context() == null ? CallContext.builder().build() : req.context().toCallContext();
        CheckResult r = plane.check(phase, ctx, req.target(), req.texts(), confirmation, req.args());
        ControlDecision d = r.decision();
        return new CheckResponse(d.outcome().name().toLowerCase(Locale.ROOT), d.control(), d.code(), d.reason(),
                d.clause(), d.isAllowed() ? null : d.refusalMessage(), r.texts(), r.redactions(), AuditRef.of(r.audit()));
    }

    AuditRef audit(AuditRequest req) {
        if (req == null || req.type() == null || req.operation() == null) {
            throw new BadRequest("type and operation are required");
        }
        AuditEvent.EventType type;
        AuditEvent.Outcome outcome;
        try {
            type = AuditEvent.EventType.valueOf(req.type().toUpperCase(Locale.ROOT));
            outcome = req.outcome() == null ? AuditEvent.Outcome.SUCCESS
                    : AuditEvent.Outcome.valueOf(req.outcome().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BadRequest("Unknown type or outcome: " + e.getMessage());
        }
        CallContext ctx = req.context() == null ? CallContext.builder().build() : req.context().toCallContext();
        return AuditRef.of(plane.recordAction(ctx, type, req.operation(), req.resource(), outcome, req.message(),
                req.details()));
    }

    private void killSwitch(HttpExchange ex, String method, String rest) throws IOException {
        KillSwitchStore store = plane.killSwitchStore();
        if (store == null) {
            send(ex, 404, new ErrorResponse("not_found", "The kill switch is not configured"));
            return;
        }
        String[] parts = rest.split("/", 2);
        String scope = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
        requireKillSwitchScope(scope);
        if (parts.length == 1) {
            requireMethod(method, "GET");
            send(ex, 200, Map.of("scope", scope, "active", store.isActive(scope)));
            return;
        }
        requireMethod(method, "POST");
        if (token == null) {
            send(ex, 403, new ErrorResponse("forbidden",
                    "Changing the kill switch needs the server to be started with a token"));
            return;
        }
        KillSwitchRequest body = read(ex, KillSwitchRequest.class);
        if (body == null || body.operator() == null || body.operator().isBlank()) {
            throw new BadRequest("operator is required");
        }
        try {
            killSwitchAction(ex, scope, parts[1], body);
        } catch (RegulusControlPlane.KillSwitchNotAuthorised e) {
            log.warn("Kill switch change refused: scope={} operator={} action={}",
                    scope, body.operator(), parts[1]);
            send(ex, 403, new KillSwitchRejection("forbidden", e.getMessage(), AuditRef.of(e.audit())));
        }
    }

    private void killSwitchAction(HttpExchange ex, String scope, String action, KillSwitchRequest body)
            throws IOException {
        switch (action) {
            case "activate" -> {
                RegulusControlPlane.KillSwitchChange c =
                        plane.activateKillSwitch(scope, body.operator(), body.reason(), KILL_SWITCH_CALLER);
                log.warn("Kill switch activated: scope={} operator={} reason={}", scope, body.operator(), body.reason());
                send(ex, 200, killSwitchResponse(c, false));
            }
            case "deactivate" -> {
                RegulusControlPlane.KillSwitchChange c = plane.requestKillSwitchDeactivation(
                        scope, body.operator(), body.reason(), KILL_SWITCH_CALLER);
                log.warn("Kill switch deactivation requested: scope={} operator={} pending_confirmation={}",
                        scope, body.operator(), c.pendingConfirmation());
                send(ex, 200, killSwitchResponse(c, true));
            }
            case "confirm" -> {
                RegulusControlPlane.KillSwitchChange c;
                try {
                    c = plane.confirmKillSwitchDeactivation(scope, body.operator(), KILL_SWITCH_CALLER);
                } catch (RegulusControlPlane.KillSwitchConfirmRejected e) {
                    log.warn("Kill switch confirmation rejected: scope={} operator={}: {}",
                            scope, body.operator(), e.getMessage());
                    send(ex, 409, new KillSwitchRejection("conflict", e.getMessage(), AuditRef.of(e.audit())));
                    return;
                }
                log.warn("Kill switch deactivated: scope={} confirmed by {}", scope, body.operator());
                send(ex, 200, killSwitchResponse(c, false));
            }
            default -> send(ex, 404, new ErrorResponse("not_found", "Unknown kill-switch action " + action));
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static KillSwitchResponse killSwitchResponse(RegulusControlPlane.KillSwitchChange c,
                                                         boolean withPending) {
        return new KillSwitchResponse(c.scope(), c.active(), withPending ? c.pendingConfirmation() : null,
                AuditRef.of(c.audit()));
    }

    private boolean authorised(HttpExchange ex) {
        if (token == null) return true;
        String header = ex.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) return false;
        return MessageDigest.isEqual(header.substring(7).getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
    }

    private static void requireMethod(String actual, String expected) {
        if (!expected.equals(actual)) throw new BadRequest("Use " + expected);
    }

    /** Refuses a scope no call can match, such as {@code Global}: switching it on would stop nothing. */
    private static void requireKillSwitchScope(String scope) {
        if (scope.equals("global")) return;
        int colon = scope.indexOf(':');
        if (colon > 0 && NAMED_KILL_SWITCH_SCOPES.contains(scope.substring(0, colon))) {
            String name = scope.substring(colon + 1);
            if (!name.isBlank() && name.equals(name.strip())) return;
        }
        throw new BadRequest("Invalid kill-switch scope '" + scope + "'; use global, app:<app_name>, "
                + "tenant:<tenant_id> or agent:<agent_name>");
    }

    private static <T> T read(HttpExchange ex, Class<T> type) throws IOException {
        byte[] body = ex.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) throw new BadRequest("Request body over " + MAX_BODY_BYTES + " bytes");
        if (body.length == 0) return null;
        return JSON.readValue(body, type);
    }

    private static void send(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    static final class BadRequest extends RuntimeException {
        BadRequest(String message) { super(message); }
    }

    /** Convenience for tests and embedding: a control plane over the given plugins. */
    public static ControlPlaneHttpServer of(RegulusPlugins plugins, int port, String token) throws IOException {
        return new ControlPlaneHttpServer(plugins.controlPlane(), "127.0.0.1", port, token, "test");
    }
}
