package group.esploro.regulus.safety.autoconfigure;

import group.esploro.regulus.killswitch.interceptor.KillSwitchManager;
import group.esploro.regulus.killswitch.interceptor.InMemoryKillSwitchStateProvider;
import group.esploro.regulus.killswitch.interceptor.KillSwitchStateProvider;
import group.esploro.regulus.killswitch.dualcontrol.DualControlKillSwitch;
import group.esploro.regulus.privacy.filter.JsonPathRedactionFilter;
import group.esploro.regulus.privacy.filter.PiiPatternFilter;
import group.esploro.regulus.privacy.filter.PrivacyFilter;
import group.esploro.regulus.privacy.filter.PrivacyFilterChain;
import group.esploro.regulus.observability.audit.AuditEvent;
import group.esploro.regulus.observability.audit.AuditLogger;
import group.esploro.regulus.policy.residency.DataResidencyEnforcer;
import group.esploro.regulus.policy.residency.GatewayRegionResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Auto-configuration for safety features.
 * Wires kill switch, privacy filters, and prompt injection detection.
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "regulus.ai.safety", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(SafetyProperties.class)
public class SafetyAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(SafetyAutoConfiguration.class);

    // === Kill Switch ===

    @Bean
    @ConditionalOnMissingBean
    public KillSwitchStateProvider killSwitchStateProvider() {
        log.info("Creating in-memory kill switch state provider");
        return new InMemoryKillSwitchStateProvider();
    }

    @Bean
    @ConditionalOnMissingBean
    public KillSwitchManager killSwitchManager(
            ApplicationEventPublisher eventPublisher,
            KillSwitchStateProvider stateProvider) {
        log.info("Creating KillSwitchManager");
        return new KillSwitchManager(eventPublisher, stateProvider);
    }

    // === Privacy Filters ===

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "regulus.ai.safety.privacy.pii-pattern", name = "enabled", havingValue = "true", matchIfMissing = true)
    public PiiPatternFilter piiPatternFilter(SafetyProperties properties) {
        log.info("Creating PII pattern filter");
        return new PiiPatternFilter();
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "regulus.ai.safety.privacy.json-path", name = "enabled", havingValue = "true", matchIfMissing = true)
    public JsonPathRedactionFilter jsonPathRedactionFilter(SafetyProperties properties) {
        var jsonConfig = properties.getPrivacy().getJsonPath();
        // Convert path strings to RedactionRules
        var rules = jsonConfig.getPaths().stream()
            .map(path -> JsonPathRedactionFilter.RedactionRule.of(path, "sensitive"))
            .toList();
        log.info("Creating JSON path redaction filter with {} rules", rules.size());
        return new JsonPathRedactionFilter(rules);
    }

    @Bean
    @ConditionalOnMissingBean
    public PrivacyFilterChain privacyFilterChain(List<PrivacyFilter> filters) {
        log.info("Creating PrivacyFilterChain with {} filters: {}",
            filters.size(),
            filters.stream().map(f -> f.getClass().getSimpleName()).toList());
        return new PrivacyFilterChain(filters);
    }

    // === Prompt Injection Detection ===

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "regulus.ai.safety.prompt-injection", name = "enabled", havingValue = "true", matchIfMissing = true)
    public PromptInjectionDetector promptInjectionDetector(SafetyProperties properties) {
        log.info("Creating prompt injection detector");
        return new RuleBasedPromptInjectionDetector();
    }

    // === Safety Guard (combines all safety checks) ===

    @Bean
    @ConditionalOnMissingBean
    public SafetyGuard safetyGuard(
            KillSwitchManager killSwitchManager,
            PrivacyFilterChain privacyFilterChain,
            PromptInjectionDetector promptInjectionDetector) {
        log.info("Creating SafetyGuard");
        return new SafetyGuard(killSwitchManager, privacyFilterChain, promptInjectionDetector);
    }

    // === Dual Control Kill Switch (4-eyes principle) ===

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "regulus.ai.safety.kill-switch.dual-control", name = "enabled", havingValue = "true", matchIfMissing = false)
    public DualControlKillSwitch dualControlKillSwitch(
            KillSwitchManager killSwitchManager,
            SafetyProperties properties) {
        var dualControlProps = properties.getKillSwitch().getDualControl();

        DualControlKillSwitch.DualControlConfig config = new DualControlKillSwitch.DualControlConfig();
        config.setDualControlEnabled(true);
        config.setRequiredApprovers(dualControlProps.getRequiredApprovers());
        config.setAllowEmergencyBypass(dualControlProps.isAllowEmergencyBypass());
        config.setAllowSelfApproval(dualControlProps.isAllowSelfApproval());
        config.setAuthorizedApprovers(dualControlProps.getAuthorizedApprovers());

        log.info("Creating DualControlKillSwitch with {} required approvers", config.getRequiredApprovers());
        return new DualControlKillSwitch(killSwitchManager, config);
    }

    // === Data Residency Enforcement ===

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "regulus.ai.safety.data-residency", name = "enabled", havingValue = "true", matchIfMissing = false)
    public DataResidencyEnforcer dataResidencyEnforcer(SafetyProperties properties,
                                                       ObjectProvider<AuditLogger> auditLoggers) {
        var residencyProps = properties.getDataResidency();

        DataResidencyEnforcer.DataResidencyConfig config = new DataResidencyEnforcer.DataResidencyConfig();
        config.setAllowedRegions(residencyProps.getAllowedRegions());
        config.setBlockViolations(residencyProps.isBlockViolations());
        config.setEnforceUkResidency(residencyProps.isEnforceUkResidency());
        config.setAllowUnknownRegions(residencyProps.isAllowUnknownRegions());

        log.info("Creating DataResidencyEnforcer with allowed regions: {}", config.getAllowedRegions());
        var gateway = residencyProps.getGateway();
        if (gateway.getUrl() == null || gateway.getUrl().isBlank()) {
            return new DataResidencyEnforcer(config);
        }

        AuditLogger auditLogger = auditLoggers.getIfAvailable();
        if (auditLogger == null) {
            throw new IllegalStateException("regulus.ai.safety.data-residency.gateway.url is set, "
                + "but there is no AuditLogger to record the region decisions");
        }
        log.info("Data residency will check models against the LLM gateway");
        return new DataResidencyEnforcer(config,
            new GatewayRegionResolver(gateway.getUrl(), gateway.getApiKey(), gateway.getTtl(),
                gateway.getOverrides()),
            resolution -> auditLogger.log(auditEvent(resolution)));
    }

    private static AuditEvent auditEvent(GatewayRegionResolver.Resolution resolution) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("modelId", resolution.modelName());
        details.put("regions", resolution.regions().stream().sorted().toList());
        details.put("gatewayUrl", resolution.gatewayUrl());
        // Absent when the gateway could not be read.
        if (resolution.responseHash() != null) {
            details.put("modelInfoSha256", resolution.responseHash());
        }
        // AuditLogger rejects an event without a correlation ID.
        String requestId = MDC.get(AuditLogger.MDC_CORRELATION_ID);
        return AuditEvent.builder()
            .type(resolution.allowed()
                ? AuditEvent.EventType.POLICY_EVALUATION : AuditEvent.EventType.POLICY_VIOLATION)
            .correlationId(requestId != null ? requestId : UUID.randomUUID().toString())
            .operation("residency.gateway")
            .resource(resolution.modelName())
            .outcome(resolution.allowed() ? AuditEvent.Outcome.SUCCESS : AuditEvent.Outcome.BLOCKED)
            .message(resolution.reason())
            .details(details)
            .build();
    }
}
