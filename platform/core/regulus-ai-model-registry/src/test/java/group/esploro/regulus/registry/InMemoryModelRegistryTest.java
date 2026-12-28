package group.esploro.regulus.registry;

import group.esploro.regulus.registry.ModelRegistryEntry.ModelType;
import group.esploro.regulus.registry.ModelRegistryEntry.Performance;
import group.esploro.regulus.registry.ModelRegistryEntry.Performance.PerformanceStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.Locale;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;

class InMemoryModelRegistryTest {

    private final InMemoryModelRegistry registry = new InMemoryModelRegistry();

    @ParameterizedTest
    @ValueSource(strings = {"name", "version", "riskTier", "status"})
    void rejectsMissingRegistrationFieldsBeforeSaving(String field) {
        var builder = ModelRegistryEntry.builder().modelId("id").name("m").version("1").type(ModelType.LLM);
        switch (field) {
            case "name" -> builder.name(null);
            case "version" -> builder.version(null);
            case "riskTier" -> builder.riskTier(null);
            case "status" -> builder.status(null);
        }

        assertThatThrownBy(() -> registry.register(builder.build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(field + " is required");
        assertThat(registry.getModelCount()).isZero();
        assertThat(registry.getAuditHistory("id")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"PROD,", ",eu-west", ",", "PROD,eu-west"})
    void deploymentAuditsOnlySuppliedDetails(String environment, String region) {
        String id = register("m", "1").modelId();
        var deployment = new ModelRegistryEntry.Deployment(environment, "GCP", region,
                Instant.now(), "ops", "c1", Map.of());

        registry.recordDeployment(id, deployment);

        assertThat(registry.getById(id).orElseThrow().status()).isEqualTo(ModelRegistryEntry.ModelStatus.DEPLOYED);
        var history = registry.getAuditHistory(id);
        assertThat(history).extracting(ModelRegistry.ModelAuditEntry::action).containsExactly("REGISTER", "DEPLOYMENT");
        var details = history.getLast().details();
        assertThat(details.values()).doesNotContainNull();
        assertThat(details.get("environment")).isEqualTo(environment);
        assertThat(details.get("region")).isEqualTo(region);
    }

    @Test
    void missingDeploymentLeavesModelAndAuditHistoryUnchanged() {
        var original = register("m", "1");
        String id = original.modelId();
        var history = registry.getAuditHistory(id);

        assertThatThrownBy(() -> registry.recordDeployment(id, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("deployment is required");
        assertThat(registry.getById(id)).contains(original);
        assertThat(registry.getAuditHistory(id)).isEqualTo(history);
    }

    @ParameterizedTest
    @CsvSource({
            "DEGRADED, UNKNOWN, PERFORMANCE_ALERT",
            "DEGRADED, NOMINAL, PERFORMANCE_ALERT",
            "CRITICAL, DEGRADED, PERFORMANCE_ALERT",
            "NOMINAL, CRITICAL, PERFORMANCE_RECOVERED"
    })
    void auditsPerformanceTransitions(PerformanceStatus next, PerformanceStatus previous, String action) {
        String id = register("m", "1").modelId();
        if (previous != PerformanceStatus.UNKNOWN) {
            registry.recordPerformance(id, measurement(previous, 0.6));
        }
        var reading = measurement(next, 0.8);

        registry.recordPerformance(id, reading);

        var event = registry.getAuditHistory(id).getLast();
        assertThat(event.action()).isEqualTo(action);
        assertThat(event.previousState()).isEqualTo(previous.name());
        assertThat(event.newState()).isEqualTo(next.name());
        assertThat(event.details()).containsEntry("metrics", reading.metrics());
    }

    @Test
    void usesStoredPerformanceEvenWhenThereIsNoPreviousAlert() {
        String id = registry.register(ModelRegistryEntry.builder()
                .name("m").version("1").type(ModelType.LLM)
                .performance(measurement(PerformanceStatus.DEGRADED, 0.7)).build()).modelId();

        registry.recordPerformance(id, measurement(PerformanceStatus.CRITICAL, 0.4));

        assertThat(registry.getAuditHistory(id).getLast().previousState()).isEqualTo("DEGRADED");
    }

    @Test
    void repeatedStatusUpdatesMetricsWithoutAnotherAlert() {
        String id = register("m", "1").modelId();
        registry.recordPerformance(id, measurement(PerformanceStatus.DEGRADED, 0.7));
        var latest = measurement(PerformanceStatus.DEGRADED, 0.6);

        registry.recordPerformance(id, latest);

        assertThat(registry.getById(id).orElseThrow().performance()).isEqualTo(latest);
        assertThat(registry.getAuditHistory(id)).extracting(ModelRegistry.ModelAuditEntry::action)
                .containsExactly("REGISTER", "PERFORMANCE_ALERT");
    }

    @Test
    void firstNominalReadingIsNotARecovery() {
        String id = register("m", "1").modelId();

        registry.recordPerformance(id, measurement(PerformanceStatus.NOMINAL, 0.9));

        assertThat(registry.getAuditHistory(id)).extracting(ModelRegistry.ModelAuditEntry::action)
                .containsExactly("REGISTER");
    }

    private static Performance measurement(PerformanceStatus status, double accuracy) {
        return new Performance(Map.of("accuracy", accuracy), Map.of(), Instant.EPOCH, status);
    }

    @Test
    void recordsPerformanceAlertWithoutMetrics() {
        String id = register("m", "1").modelId();
        var performance = new ModelRegistryEntry.Performance(null, Map.of(), Instant.now(),
                ModelRegistryEntry.Performance.PerformanceStatus.DEGRADED);

        registry.recordPerformance(id, performance);

        assertThat(registry.getById(id).orElseThrow().performance()).isEqualTo(performance);
        var history = registry.getAuditHistory(id);
        assertThat(history).extracting(ModelRegistry.ModelAuditEntry::action)
                .containsExactly("REGISTER", "PERFORMANCE_ALERT");
        assertThat(history.getLast().details()).isEmpty();
    }

    @Test
    void getLatestVersionOrdersVersionsNumericallyNotAsStrings() {
        register("m", "1.9.0");
        register("m", "1.10.0");

        assertThat(registry.getLatestVersion("m").orElseThrow().version()).isEqualTo("1.10.0");
    }

    @Test
    void getVersionsByNameReturnsNewestFirst() {
        register("m", "1.2");
        register("m", "1.9.0");
        register("m", "2.0.0");
        register("m", "1.10.0");

        List<String> versions = registry.getVersionsByName("m").stream()
                .map(ModelRegistryEntry::version)
                .toList();

        assertThat(versions).containsExactly("2.0.0", "1.10.0", "1.9.0", "1.2");
    }

    @Test
    void nonNumericVersionsDoNotThrow() {
        register("m", "1.0.0-rc1");
        register("m", "1.0.0");
        register("m", "1.0.1");
        register("m", "1.10.0");
        register("m", "1.9a");

        assertThatCode(() -> {
            registry.getVersionsByName("m");
            registry.getLatestVersion("m");
        }).doesNotThrowAnyException();
        assertThat(registry.getVersionsByName("m")).hasSize(5);
    }


    @Test
    void getAuditHistoryReturnsUnmodifiableCopy() {
        ModelRegistryEntry entry = registry.register(ModelRegistryEntry.builder()
                .name("m")
                .version("1.0")
                .type(ModelType.LLM)
                .build());
        String id = entry.modelId();

        List<ModelRegistry.ModelAuditEntry> history = registry.getAuditHistory(id);
        assertThatThrownBy(history::clear)
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(registry.getAuditHistory(id))
                .hasSize(1)
                .extracting(ModelRegistry.ModelAuditEntry::action)
                .containsExactly("REGISTER");
    }

    @Test
    void getAuditHistoryReturnsSnapshotUnchangedByLaterUpdates() {
        ModelRegistryEntry entry = registry.register(ModelRegistryEntry.builder()
                .name("m")
                .version("1.0")
                .type(ModelType.LLM)
                .build());
        String id = entry.modelId();

        List<ModelRegistry.ModelAuditEntry> before = registry.getAuditHistory(id);
        assertThat(before).hasSize(1);

        registry.updateStatus(id, ModelRegistryEntry.ModelStatus.VALIDATION, "tester");

        assertThat(before).hasSize(1);
        assertThat(registry.getAuditHistory(id))
                .hasSize(2)
                .extracting(ModelRegistry.ModelAuditEntry::action)
                .containsExactly("REGISTER", "STATUS_CHANGE");
    }

    @Test
    void getAuditHistoryForUnknownModelIsEmptyAndUnmodifiable() {
        List<ModelRegistry.ModelAuditEntry> history = registry.getAuditHistory("unknown");
        assertThat(history).isEmpty();
        assertThatThrownBy(() -> history.add(null))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void rejectsMissingPerformanceStatusBeforeSaving() {
        String id = register("m", "1").modelId();
        var performance = new ModelRegistryEntry.Performance(Map.of(), Map.of(), Instant.now(), null);

        assertThatThrownBy(() -> registry.recordPerformance(id, performance))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("performance status is required");
        assertThat(registry.getById(id).orElseThrow().performance()).isNull();
        assertThat(registry.getAuditHistory(id)).hasSize(1);
    }

    @Test
    void preservesMetricsForPerformanceAlerts() {
        String id = register("m", "1").modelId();
        var metrics = Map.of("accuracy", 0.7);
        var performance = new ModelRegistryEntry.Performance(metrics, Map.of(), Instant.now(),
                ModelRegistryEntry.Performance.PerformanceStatus.CRITICAL);

        registry.recordPerformance(id, performance);

        assertThat(registry.getAuditHistory(id).getLast().details()).containsOnlyKeys("metrics")
                .containsEntry("metrics", metrics);
    }

    @Test
    void generatedIdIgnoresTurkishDefaultLocale() {
        Locale previous = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            var entry = registry.register(ModelRegistryEntry.builder()
                    .name("CREDIT RISK")
                    .version("1.0.0")
                    .type(ModelType.LLM)
                    .build());
            assertThat(entry.modelId()).startsWith("credit-risk-1-0-0-");
        } finally {
            Locale.setDefault(previous);
        }
    }

    private ModelRegistryEntry register(String name, String version) {
        return registry.register(ModelRegistryEntry.builder()
                .name(name)
                .version(version)
                .type(ModelType.LLM)
                .build());
    }
}
