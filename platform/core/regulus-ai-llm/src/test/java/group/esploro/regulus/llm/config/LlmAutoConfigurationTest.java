package group.esploro.regulus.llm.config;

import group.esploro.regulus.llm.resilience.ResilienceConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Locale;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

class LlmAutoConfigurationTest {

    private final Locale originalLocale = Locale.getDefault();

    @AfterEach
    void restoreLocale() {
        Locale.setDefault(originalLocale);
    }

    @ParameterizedTest
    @ValueSource(strings = {"en-GB", "tr-TR"})
    void matchesEveryPresetNameInAnyCaseAndLocale(String languageTag) {
        Locale.setDefault(Locale.forLanguageTag(languageTag));

        assertPreset("defaults", ResilienceConfig::defaults);
        assertPreset("high-throughput", ResilienceConfig::highThroughput);
        assertPreset("low-latency", ResilienceConfig::lowLatency);
        assertPreset("financial", ResilienceConfig::financial);
    }

    @ParameterizedTest
    @ValueSource(strings = {"financal", "low_latency", "bogus"})
    void unknownPresetUsesDefaults(String preset) {
        assertSameSettings(LlmAutoConfiguration.fromPreset(preset), ResilienceConfig.defaults());
    }

    private static void assertPreset(String name, Supplier<ResilienceConfig> expected) {
        for (String value : new String[] {name, name.toUpperCase(Locale.ROOT), " " + name + " "}) {
            LlmProperties properties = new LlmProperties();
            properties.getResilience().setPreset(value);

            assertSameSettings(new LlmAutoConfiguration().resilienceConfig(properties), expected.get());
        }
    }

    private static void assertSameSettings(ResilienceConfig actual, ResilienceConfig expected) {
        assertThat(actual).usingRecursiveComparison().isEqualTo(expected);
    }
}
