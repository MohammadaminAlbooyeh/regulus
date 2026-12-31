package group.esploro.regulus.adk.plugins;

import group.esploro.regulus.identity.Principal;
import group.esploro.regulus.policy.model.PolicyContext;

import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * What a Regulus control knows about one call: who, in which session, for what purpose and in
 * which region. The ADK plugins build it from the ADK callback context and the session state
 * keys in {@link RegulusState}; the {@code regulus-server} control plane builds it from the JSON
 * request. It carries no ADK types, so the same controls run in-process and over HTTP.
 *
 * @param appName           ADK app name
 * @param agentName         agent being run
 * @param tenantId          tenant, if the deployment is multi-tenant
 * @param userId            ADK user id
 * @param sessionId         ADK session id
 * @param invocationId      ADK invocation id; used as the audit correlation id
 * @param purposeCode       purpose of processing for this call (GDPR Art. 5(1)(b))
 * @param subjectId         data subject the call is about, if any
 * @param region            region the call is processed in, if known
 * @param identityExpiresAt expiry of the caller's token, if an identity is bound
 * @param identityAdapter   id of the identity adapter that authenticated the caller, if known
 * @param principalType     the caller's principal type ({@code HUMAN}, {@code SERVICE} or {@code AGENT}, in any case),
 *                          if known; any other value is treated as unknown
 * @param attributes        further policy attributes, for example {@code vulnerable_customer}
 */
public record CallContext(
        String appName,
        String agentName,
        String tenantId,
        String userId,
        String sessionId,
        String invocationId,
        String purposeCode,
        String subjectId,
        String region,
        Instant identityExpiresAt,
        String identityAdapter,
        String principalType,
        Map<String, String> attributes) {

    public CallContext {
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
        principalType = knownPrincipalType(principalType);
    }

    /** The constructor from before #142, for a caller without a known identity adapter or principal type. */
    public CallContext(String appName, String agentName, String tenantId, String userId, String sessionId,
                       String invocationId, String purposeCode, String subjectId, String region,
                       Instant identityExpiresAt, Map<String, String> attributes) {
        this(appName, agentName, tenantId, userId, sessionId, invocationId, purposeCode, subjectId, region,
                identityExpiresAt, null, null, attributes);
    }

    /**
     * {@code HUMAN}, {@code SERVICE} or {@code AGENT} in any case, normalised to upper case. Anything else
     * is unknown ({@code null}), so a typo can never reach the audit trail as a new principal type.
     */
    private static String knownPrincipalType(String value) {
        if (value == null) return null;
        String upper = value.strip().toUpperCase(Locale.ROOT);
        for (Principal.PrincipalType type : Principal.PrincipalType.values()) {
            if (type.name().equals(upper)) return upper;
        }
        return null;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * The policy-model context a {@link PolicyDecider} sees for a call to {@code targetId}.
     *
     * @param targetKind {@code "model"} or {@code "tool"}
     * @param targetId   model id or tool name
     */
    public PolicyContext toPolicyContext(String targetKind, String targetId) {
        return toPolicyContext(targetKind, targetId, Map.of());
    }

    /**
     * The policy-model context for a call to {@code targetId}, including the tool arguments of
     * a {@code tool} call. Arguments are published as {@code args.<name>} attributes; nested
     * maps are flattened with dotted names (for example {@code args.order.total}) and only
     * string, number and boolean values are kept, so the policy language can match them with
     * {@code when.args.<name>}.
     *
     * @param targetKind {@code "model"} or {@code "tool"}
     * @param targetId   model id or tool name
     * @param args       tool arguments, or {@code null} when the call has none
     */
    public PolicyContext toPolicyContext(String targetKind, String targetId, Map<String, Object> args) {
        PolicyContext.Builder b = PolicyContext.builder()
                .purposeCode(purposeCode)
                .userId(userId)
                .correlationId(invocationId)
                .attribute(PolicyDecider.TARGET_KIND, targetKind);
        if (targetId != null) b.attribute(PolicyDecider.TARGET_ID, targetId);
        if (tenantId != null) b.attribute("regulus.tenant", tenantId);
        if (subjectId != null) b.attribute("regulus.subject_id", subjectId);
        if (identityAdapter != null) b.attribute("regulus.identity.adapter", identityAdapter);
        if (principalType != null) b.attribute("regulus.principal_type", principalType);
        attributes.forEach(b::attribute);
        addArgs("", args, b);
        return b.build();
    }

    private static void addArgs(String prefix, Map<?, ?> args, PolicyContext.Builder b) {
        if (args == null || args.isEmpty()) {
            return;
        }
        args.forEach((rawKey, value) -> {
            if (rawKey == null || value == null) {
                return;
            }
            String key = String.valueOf(rawKey);
            if (key.isBlank()) {
                return;
            }
            String path = prefix.isEmpty() ? key : prefix + "." + key;
            if (value instanceof Map<?, ?> nested) {
                addArgs(path, nested, b);
            } else if (value instanceof String || value instanceof Number || value instanceof Boolean) {
                b.attribute("args." + path, String.valueOf(value));
            }
        });
    }

    public static final class Builder {
        private String appName;
        private String agentName;
        private String tenantId;
        private String userId;
        private String sessionId;
        private String invocationId;
        private String purposeCode;
        private String subjectId;
        private String region;
        private Instant identityExpiresAt;
        private String identityAdapter;
        private String principalType;
        private final Map<String, String> attributes = new HashMap<>();

        public Builder appName(String v) { this.appName = v; return this; }
        public Builder agentName(String v) { this.agentName = v; return this; }
        public Builder tenantId(String v) { this.tenantId = v; return this; }
        public Builder userId(String v) { this.userId = v; return this; }
        public Builder sessionId(String v) { this.sessionId = v; return this; }
        public Builder invocationId(String v) { this.invocationId = v; return this; }
        public Builder purposeCode(String v) { this.purposeCode = v; return this; }
        public Builder subjectId(String v) { this.subjectId = v; return this; }
        public Builder region(String v) { this.region = v; return this; }
        public Builder identityExpiresAt(Instant v) { this.identityExpiresAt = v; return this; }
        public Builder identityAdapter(String v) { this.identityAdapter = v; return this; }
        public Builder principalType(String v) { this.principalType = v; return this; }

        public Builder attribute(String key, String value) {
            if (key != null && value != null) attributes.put(key, value);
            return this;
        }

        public Builder attributes(Map<String, String> values) {
            if (values != null) values.forEach(this::attribute);
            return this;
        }

        public CallContext build() {
            return new CallContext(appName, agentName, tenantId, userId, sessionId, invocationId,
                    purposeCode, subjectId, region, identityExpiresAt, identityAdapter, principalType, attributes);
        }
    }
}
