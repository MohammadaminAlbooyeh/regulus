package group.esploro.regulus.llm.cost;

import group.esploro.regulus.llm.LlmResponse.CostEstimate;
import group.esploro.regulus.llm.LlmResponse.TokenUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CostCalculatorTest {

    private static final double DELTA = 1e-9;

    private final CostCalculator calculator = new CostCalculator();
    private final Locale defaultLocale = Locale.getDefault();

    @AfterEach
    void restoreLocale() {
        Locale.setDefault(defaultLocale);
    }

    @Test
    void pricesKnownModelPerMillionTokens() {
        CostEstimate cost = calculator.calculate("gpt-4o-mini", new TokenUsage(1_000_000, 1_000_000, 2_000_000));

        assertThat(cost.inputCost()).isCloseTo(0.15, within());
        assertThat(cost.outputCost()).isCloseTo(0.60, within());
        assertThat(cost.totalCost()).isCloseTo(0.75, within());
        assertThat(cost.currency()).isEqualTo("USD");
    }

    @Test
    void matchesModelNamesCaseInsensitivelyAndIgnoresSurroundingSpaces() {
        double expected = calculator.calculate("gpt-4o", new TokenUsage(1_000_000, 0, 1_000_000)).inputCost();

        assertThat(calculator.calculate("  GPT-4o  ", new TokenUsage(1_000_000, 0, 1_000_000)).inputCost())
                .isCloseTo(expected, within());
    }

    @Test
    void unknownModelUsesDefaultPriceAndNullModelIsFree() {
        assertThat(calculator.getInputPricePerMillion("some-unknown-model")).isEqualTo(5.0);
        assertThat(calculator.getOutputPricePerMillion("some-unknown-model")).isEqualTo(15.0);
        assertThat(calculator.calculate(null, new TokenUsage(1_000_000, 1_000_000, 2_000_000)).totalCost())
                .isEqualTo(0.0);
    }

    @Test
    void pricesUpperCaseNamesTheSameUnderTurkishLocale() {
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));

        assertThat(calculator.getInputPricePerMillion("GPT-4O-MINI")).isEqualTo(0.15);
        assertThat(calculator.getOutputPricePerMillion("GPT-4O-MINI")).isEqualTo(0.60);
        assertThat(calculator.getInputPricePerMillion("GEMINI-1.5-PRO")).isEqualTo(1.25);
        assertThat(calculator.getInputPricePerMillion("CLAUDE-3-HAIKU")).isEqualTo(0.25);
    }

    @Test
    void rejectsNullUsage() {
        assertThatThrownBy(() -> calculator.calculate("gpt-4o", null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("usage");
    }

    @Test
    void rejectsNegativeTokenCounts() {
        assertThatThrownBy(() -> calculator.calculate("gpt-4o", new TokenUsage(-1, 0, -1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("promptTokens must not be negative: -1");
        assertThatThrownBy(() -> calculator.calculate("gpt-4o", new TokenUsage(0, -5, -5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("completionTokens must not be negative: -5");
        assertThatThrownBy(() -> calculator.estimate("gpt-4o", "hello", -500))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("estimatedOutputTokens must not be negative: -500");
    }

    private static org.assertj.core.data.Offset<Double> within() {
        return org.assertj.core.data.Offset.offset(DELTA);
    }
}
