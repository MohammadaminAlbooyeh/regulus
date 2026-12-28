package group.esploro.regulus.agents.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RateLimiterTest {

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void rejectsNonPositiveRequestsPerSecond(int rate) {
        assertThatThrownBy(() -> new RateLimiter(rate, 2))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("requestsPerSecond");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void rejectsNonPositiveBurstCapacity(int capacity) {
        assertThatThrownBy(() -> new RateLimiter(1, capacity))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("burstCapacity");
    }

    @Test
    void consumesBurstPerClientAndBlocksFurtherRequests() {
        RateLimiter limiter = new RateLimiter(1, 2);

        assertThat(limiter.allowRequest("client-a")).isTrue();
        assertThat(limiter.allowRequest("client-a")).isTrue();
        assertThat(limiter.allowRequest("client-a")).isFalse();
        assertThat(limiter.allowRequest("client-b")).isTrue();
    }

    @Test
    void reportsRemainingTokensAndResetTime() {
        RateLimiter limiter = new RateLimiter(1, 2);

        assertThat(limiter.getRemainingTokens("unknown-client")).isEqualTo(2);

        limiter.allowRequest("client-a");
        limiter.allowRequest("client-a");
        assertThat(limiter.allowRequest("client-a")).isFalse();

        Instant resetTime = limiter.getResetTime("client-a");
        assertThat(resetTime).isNotNull().isAfterOrEqualTo(Instant.now());
    }

    @Test
    void refillKeepsTheTimeEarnedByAPartialToken() {
        AtomicLong now = new AtomicLong(0);
        RateLimiter limiter = new RateLimiter(3, 3, now::get);
        for (int i = 0; i < 3; i++) {
            assertThat(limiter.allowRequest("client-a")).isTrue();
        }

        now.set(200);   // 0.6 of a token
        assertThat(limiter.allowRequest("client-a")).isFalse();
        now.set(400);   // 1.2 tokens: one is added, 0.2 carries over
        assertThat(limiter.allowRequest("client-a")).isTrue();
        now.set(700);   // 0.2 + 0.9 = 1.1 tokens since the last refill
        assertThat(limiter.allowRequest("client-a")).isTrue();
    }

    @Test
    void clientSlightlyFasterThanTheRateGetsTheConfiguredRate() {
        AtomicLong now = new AtomicLong(0);
        RateLimiter limiter = new RateLimiter(3, 3, now::get);
        for (int i = 0; i < 3; i++) {
            limiter.allowRequest("client-a");
        }

        int allowed = 0;
        for (long t = 300; t <= 10_000; t += 300) {
            now.set(t);
            if (limiter.allowRequest("client-a")) {
                allowed++;
            }
        }

        // 3 tokens per second over the 9.9 s after the burst: 29 requests, not about 17
        assertThat(allowed).isEqualTo(29);
    }

    @Test
    void consumptionDuringRefillKeepsTheEarnedTokens() {
        AtomicLong now = new AtomicLong(0);
        AtomicReference<Runnable> duringRefill = new AtomicReference<>();
        RateLimiter limiter = new RateLimiter(10, 5, () -> {
            Runnable other = duringRefill.getAndSet(null);
            if (other != null) {
                other.run();
            }
            return now.get();
        });
        for (int i = 0; i < 3; i++) {
            assertThat(limiter.allowRequest("client-a")).isTrue();
        }

        // Another call, still at 0 ms, takes a token after the outer call has read the
        // balance. The outer call then sees 200 ms, which has earned 2 tokens.
        AtomicBoolean otherAllowed = new AtomicBoolean();
        duringRefill.set(() -> {
            otherAllowed.set(limiter.allowRequest("client-a"));
            now.set(200);
        });

        assertThat(limiter.allowRequest("client-a")).isTrue();
        assertThat(otherAllowed).isTrue();
        // 2 left after the burst + 2 earned - 2 consumed
        assertThat(limiter.getRemainingTokens("client-a")).isEqualTo(2);

        now.set(300);   // the clock advanced by exactly the 2 earned tokens, so one more is due
        assertThat(limiter.getRemainingTokens("client-a")).isEqualTo(3);
    }

    @Test
    void idleTimeDoesNotBuildUpBeyondCapacity() {
        AtomicLong now = new AtomicLong(0);
        RateLimiter limiter = new RateLimiter(3, 3, now::get);
        for (int i = 0; i < 3; i++) {
            limiter.allowRequest("client-a");
        }

        now.set(60_000);
        for (int i = 0; i < 3; i++) {
            assertThat(limiter.allowRequest("client-a")).isTrue();
        }
        assertThat(limiter.allowRequest("client-a")).isFalse();

        now.set(60_200);   // the full bucket reset the clock, so this is only 0.6 of a token
        assertThat(limiter.allowRequest("client-a")).isFalse();
        now.set(60_340);
        assertThat(limiter.allowRequest("client-a")).isTrue();
    }
}
