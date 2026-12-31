package group.esploro.regulus.adk.plugins;

import group.esploro.regulus.observability.audit.AuditEvent;
import group.esploro.regulus.observability.audit.integrity.AuditChain;
import group.esploro.regulus.observability.audit.integrity.HashChainAuditChain;
import group.esploro.regulus.observability.audit.integrity.SealedAuditEvent;
import group.esploro.regulus.observability.audit.integrity.ChainHead;
import group.esploro.regulus.observability.audit.AuditLogger;
import org.slf4j.MDC;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The hash-chained record of what Regulus decided and what the agent did. Every event is sealed
 * by an {@link AuditChain} (SHA-256 over the previous hash and the canonical event) and then
 * handed to an {@link AuditSink}. A sink failure propagates, so an ADK run fails rather than
 * continuing without its audit record.
 *
 * <p>Every control records its own non-allow decisions here at the moment it decides. That is
 * why a call blocked by an early plugin is still audited, even though ADK skips the later
 * plugins' callbacks once one returns a value.
 */
public final class AuditTrail {

    private final AuditSink sink;
    private final AuditChain chain;
    private final Clock clock;
    private final String policyDigest;

    /**
     * Creates a trail that continues the chain {@code sink} already holds (see
     * {@link AuditSink#lastSealed()}), or starts a new chain at the genesis hash when it holds none.
     */
    public AuditTrail(AuditSink sink) {
        this(sink, (String) null);
    }

    /**
     * Like {@link #AuditTrail(AuditSink)}, and every decision this trail records carries
     * {@code policyDigest} as {@code details.policy_digest}, next to {@code profile}, so the hash
     * chain covers which policy rules made the decision.
     *
     * @param policyDigest a digest of the loaded policy files, or {@code null} to record none
     */
    public AuditTrail(AuditSink sink, String policyDigest) {
        this(sink, chainContinuing(sink), Clock.systemUTC(), policyDigest);
    }

    public AuditTrail(AuditSink sink, AuditChain chain, Clock clock) {
        this(sink, chain, clock, null);
    }

    public AuditTrail(AuditSink sink, AuditChain chain, Clock clock, String policyDigest) {
        this.sink = sink;
        this.chain = chain;
        this.clock = clock;
        this.policyDigest = policyDigest;
    }

    public AuditSink sink() { return sink; }

    /** The digest recorded on every decision, or {@code null} when there is none. */
    public String policyDigest() { return policyDigest; }

    private static AuditChain chainContinuing(AuditSink sink) {
    return sink.lastSealed()
            .map(last -> (AuditChain) new HashChainAuditChain(last.chainId(),
                    new ChainHead(last.chainIndex(), last.eventHash()), null))
            .orElseGet(HashChainAuditChain::new);
    }


    /** Seals {@code event} onto the chain and emits it. */
    public synchronized SealedAuditEvent record(AuditEvent event) {
        SealedAuditEvent sealed = chain.append(withRequestCorrelation(event));
        sink.emitSealed(sealed);
        return sealed;
    }

    private static AuditEvent withRequestCorrelation(AuditEvent event) {
        String requestId = MDC.get(AuditLogger.MDC_CORRELATION_ID);

        if (event == null || requestId == null) {
            return event;
        }

        Map<String, String> metadata = new LinkedHashMap<>(
                event.metadata() == null ? Map.of() : event.metadata());

        metadata.put(AuditLogger.METADATA_REQUEST_CORRELATION_ID, requestId);

        return new AuditEvent(
                event.eventId(),
                event.type(),
                event.timestamp(),
                event.correlationId(),
                event.userId(),
                event.agentId(),
                event.operation(),
                event.resource(),
                event.outcome(),
                event.message(),
                event.details(),
                java.util.Collections.unmodifiableMap(metadata));
    }

    /** Verifies a chain previously produced by this trail (or read back from a sink). */
    public boolean verify(List<SealedAuditEvent> events) {
        return chain.verify(events);
    }

    /**
     * Records a control decision.
     *
     * @param profileId the active compliance profile
     * @param ctx       the call
     * @param phase     {@code run}, {@code agent}, {@code model}, {@code tool} or {@code model_output}
     * @param target    the agent, model id or tool name the decision applies to
     * @param decision  the decision
     * @param extra     further details (redaction counts, model tier, ...); values must be JSON
     *                  scalars, lists or maps
     */
    public SealedAuditEvent recordDecision(String profileId, CallContext ctx, String phase, String target,
                                           ControlDecision decision, Map<String, Object> extra) {
        Map<String, Object> details = new TreeMap<>();
        put(details, "phase", phase);
        put(details, "control", decision.control());
        put(details, "decision", decision.outcome().name().toLowerCase(Locale.ROOT));
        put(details, "code", decision.code());
        put(details, "clause", decision.clause());
        put(details, "profile", profileId);
        put(details, "policy_digest", policyDigest);
        if (extra != null) extra.forEach((k, v) -> put(details, k, v));

        AuditEvent.EventType type = switch (decision.outcome()) {
            case BLOCK, HALT -> AuditEvent.EventType.POLICY_VIOLATION;
            case REQUIRE_CONFIRMATION -> AuditEvent.EventType.POLICY_EVALUATION;
            case ALLOW -> "regulus-privacy".equals(decision.control())
                    ? AuditEvent.EventType.PRIVACY_REDACTION
                    : AuditEvent.EventType.POLICY_EVALUATION;
        };
        AuditEvent.Outcome outcome = switch (decision.outcome()) {
            case BLOCK, HALT -> AuditEvent.Outcome.BLOCKED;
            case REQUIRE_CONFIRMATION -> AuditEvent.Outcome.PARTIAL;
            case ALLOW -> AuditEvent.Outcome.SUCCESS;
        };
        return record(event(ctx, type, "decision." + phase, target, outcome, decision.reason(), details));
    }

    /**
     * Records something the agent did (an agent start, a model call, a tool call, an error).
     *
     * @param operation for example {@code agent.start}, {@code model.call}, {@code tool.call}
     */
    public SealedAuditEvent recordAction(CallContext ctx, AuditEvent.EventType type, String operation,
                                         String resource, AuditEvent.Outcome outcome, String message,
                                         Map<String, Object> details) {
        Map<String, Object> d = new TreeMap<>();
        if (details != null) details.forEach((k, v) -> put(d, k, v));
        return record(event(ctx, type, operation, resource, outcome, message, d));
    }

    private AuditEvent event(CallContext ctx, AuditEvent.EventType type, String operation, String resource,
                             AuditEvent.Outcome outcome, String message, Map<String, Object> details) {
        Map<String, String> metadata = new TreeMap<>();
        if (ctx != null) {
            putString(metadata, "app", ctx.appName());
            putString(metadata, "session_id", ctx.sessionId());
            putString(metadata, "tenant_id", ctx.tenantId());
            putString(metadata, "purpose_code", ctx.purposeCode());
            putString(metadata, "subject_id", ctx.subjectId());
            putString(metadata, "region", ctx.region());
            putString(metadata, "identity_adapter", ctx.identityAdapter());
            putString(metadata, "principal_type", ctx.principalType());
        }
        return AuditEvent.builder()
                .eventId(UUID.randomUUID().toString())
                .type(type)
                .timestamp(clock.instant())
                .correlationId(ctx == null ? null : ctx.invocationId())
                .userId(ctx == null ? null : ctx.userId())
                .agentId(ctx == null ? null : ctx.agentName())
                .operation(operation)
                .resource(resource)
                .outcome(outcome)
                .message(message)
                .details(details)
                .metadata(metadata)
                .build();
    }

    /** The flat map form of a sealed event, as handed to {@link AuditSink#emit(Map)}. */
    public static Map<String, Object> toMap(SealedAuditEvent sealed) {
        AuditEvent e = sealed.event();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event_id", e.eventId());
        m.put("occurred_at", e.timestamp() == null ? null : e.timestamp().toString());
        m.put("type", e.type() == null ? null : e.type().name());
        m.put("operation", e.operation());
        m.put("resource", e.resource());
        m.put("outcome", e.outcome() == null ? null : e.outcome().name());
        m.put("agent", e.agentId());
        m.put("user", e.userId());
        m.put("invocation_id", e.correlationId());
        m.put("message", e.message());
        m.put("details", e.details());
        m.put("metadata", e.metadata());
        m.put("chain_index", sealed.chainIndex());
        m.put("prev_event_hash", sealed.previousEventHash());
        m.put("event_hash", sealed.eventHash());
        return m;
    }

    private static void put(Map<String, Object> m, String k, Object v) {
        if (k != null && v != null) m.put(k, v);
    }

    private static void putString(Map<String, String> m, String k, String v) {
        if (v != null) m.put(k, v);
    }
}
