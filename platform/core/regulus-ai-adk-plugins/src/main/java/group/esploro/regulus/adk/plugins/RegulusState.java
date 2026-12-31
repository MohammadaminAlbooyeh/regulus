package group.esploro.regulus.adk.plugins;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.util.Map;

/**
 * ADK session-state keys the Regulus plugins read. Set them when you create the session or per
 * turn through {@code Runner.runAsync(..., stateDelta)}. The Python adapter and the
 * {@code regulus-server} API use the same names.
 *
 * <pre>{@code
 * runner.runAsync(userId, sessionId, message, RunConfig.builder().build(),
 *     Map.of(RegulusState.PURPOSE_CODE, "claims-triage",
 *            RegulusState.REGION, "europe-west2",
 *            RegulusState.ATTRIBUTE_PREFIX + "vulnerable_customer", "false"));
 * }</pre>
 */
public final class RegulusState {

    /** Purpose of processing for the call, checked by {@code purpose-binding} profiles. */
    public static final String PURPOSE_CODE = "regulus.purpose_code";
    /** The data subject the call is about. */
    public static final String SUBJECT_ID = "regulus.subject_id";
    /** Tenant id; also a kill-switch scope ({@code tenant:<id>}). */
    public static final String TENANT_ID = "regulus.tenant_id";
    /** Region the call is processed in, checked by the data-residency plugin. */
    public static final String REGION = "regulus.region";
    /** ISO-8601 expiry of the caller's token, checked by the identity-expiry guard. */
    public static final String IDENTITY_EXPIRES_AT = "regulus.identity.expires_at";
    /** Id of the identity adapter that authenticated the caller, for example {@code oidc}; recorded on audit events. */
    public static final String IDENTITY_ADAPTER = "regulus.identity.adapter";
    /** The caller's principal type: {@code HUMAN}, {@code SERVICE} or {@code AGENT} in any case; other values are ignored. */
    public static final String PRINCIPAL_TYPE = "regulus.principal_type";
    /** Prefix for policy attributes: {@code regulus.attr.vulnerable_customer} becomes {@code vulnerable_customer}. */
    public static final String ATTRIBUTE_PREFIX = "regulus.attr.";

    private RegulusState() {}

    /** Reads the Regulus keys from an ADK session-state map into a context builder. */
    public static CallContext.Builder read(Map<String, ?> state) {
        CallContext.Builder b = CallContext.builder();
        if (state == null) return b;
        b.purposeCode(string(state.get(PURPOSE_CODE)))
                .subjectId(string(state.get(SUBJECT_ID)))
                .tenantId(string(state.get(TENANT_ID)))
                .region(string(state.get(REGION)))
                .identityExpiresAt(instant(state.get(IDENTITY_EXPIRES_AT)))
                .identityAdapter(string(state.get(IDENTITY_ADAPTER)))
                .principalType(string(state.get(PRINCIPAL_TYPE)));
        state.forEach((key, value) -> {
            if (key.startsWith(ATTRIBUTE_PREFIX)) {
                String name = key.substring(ATTRIBUTE_PREFIX.length());
                if (!name.isBlank()) {
                    String text = PolicyContexts.attributeValue(name, value);
                    if (text != null && !text.isBlank()) {
                        b.attribute(name, text);
                    }
                }
            }
        });
        return b;
    }

    private static String string(Object value) {
        if (value == null) return null;
        String s = value.toString();
        return s.isBlank() ? null : s;
    }

    private static Instant instant(Object value) {
        if (value instanceof Instant i) return i;
        if (value instanceof TemporalAccessor t) {
            try {
                return Instant.from(t);
            } catch (DateTimeException e) {
                return Instant.EPOCH;
            }
        }
        String s = string(value);
        if (s == null) return null;
        try {
            return Instant.parse(s);
        } catch (DateTimeParseException e) {
            // An unparseable expiry is treated as already expired: fail closed.
            return Instant.EPOCH;
        }
    }
}
