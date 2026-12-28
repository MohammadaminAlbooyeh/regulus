package group.esploro.regulus.agents.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Simple token bucket rate limiter.
 * Limits requests per client based on configurable rates.
 */
public class RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);

    private final int requestsPerSecond;
    private final int burstCapacity;
    private final LongSupplier clock;
    private final Map<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final Duration cleanupInterval = Duration.ofMinutes(5);
    private volatile Instant lastCleanup = Instant.now();

    public RateLimiter(int requestsPerSecond, int burstCapacity) {
        this(requestsPerSecond, burstCapacity, System::currentTimeMillis);
    }

    /**
     * Creates a rate limiter that reads the time, in milliseconds, from the given clock.
     * Lets tests check the refill maths without sleeping.
     */
    RateLimiter(int requestsPerSecond, int burstCapacity, LongSupplier clock) {
        if (requestsPerSecond <= 0) {
            throw new IllegalArgumentException("requestsPerSecond must be > 0, got " + requestsPerSecond);
        }
        if (burstCapacity <= 0) {
            throw new IllegalArgumentException("burstCapacity must be > 0, got " + burstCapacity);
        }
        this.requestsPerSecond = requestsPerSecond;
        this.burstCapacity = burstCapacity;
        this.clock = clock;
        log.info("Rate limiter initialized (rate={}/s, burst={})", requestsPerSecond, burstCapacity);
    }

    /**
     * Check if a request should be allowed.
     *
     * @param clientId the client identifier (IP, API key, etc.)
     * @return true if the request is allowed
     */
    public boolean allowRequest(String clientId) {
        cleanupIfNeeded();

        TokenBucket bucket = buckets.computeIfAbsent(clientId,
            k -> new TokenBucket(requestsPerSecond, burstCapacity, clock));

        boolean allowed = bucket.tryConsume();

        if (!allowed) {
            log.warn("Rate limit exceeded for client: {}", maskClientId(clientId));
        }

        return allowed;
    }

    /**
     * Get remaining tokens for a client.
     */
    public int getRemainingTokens(String clientId) {
        TokenBucket bucket = buckets.get(clientId);
        return bucket != null ? bucket.getAvailableTokens() : burstCapacity;
    }

    /**
     * Get the reset time for a client's rate limit.
     */
    public Instant getResetTime(String clientId) {
        TokenBucket bucket = buckets.get(clientId);
        return bucket != null ? bucket.getResetTime() : Instant.now();
    }

    private void cleanupIfNeeded() {
        Instant now = Instant.now();
        if (Duration.between(lastCleanup, now).compareTo(cleanupInterval) > 0) {
            lastCleanup = now;
            // Remove stale buckets (not accessed in the last cleanup interval)
            buckets.entrySet().removeIf(entry ->
                Duration.between(entry.getValue().getLastAccess(), now).compareTo(cleanupInterval) > 0);
            log.debug("Cleaned up rate limiter buckets, remaining: {}", buckets.size());
        }
    }

    private String maskClientId(String clientId) {
        if (clientId == null || clientId.length() < 8) return "****";
        return clientId.substring(0, 4) + "****";
    }

    /**
     * Token bucket implementation.
     */
    private static class TokenBucket {
        private final int refillRate; // tokens per second
        private final int capacity;
        private final AtomicReference<State> state;
        private final LongSupplier clock;
        private volatile Instant lastAccess = Instant.now();

        TokenBucket(int refillRate, int capacity, LongSupplier clock) {
            this.refillRate = refillRate;
            this.capacity = capacity;
            this.clock = clock;
            this.state = new AtomicReference<>(new State(capacity, clock.getAsLong()));
        }

        boolean tryConsume() {
            lastAccess = Instant.now();
            while (true) {
                State current = state.get();
                State refilled = refill(current, clock.getAsLong());
                if (refilled.tokens() == 0) {
                    return false;
                }
                State consumed = new State(refilled.tokens() - 1, refilled.lastRefill());
                // A failed swap means another call changed the bucket: refill again from its state
                if (state.compareAndSet(current, consumed)) {
                    return true;
                }
            }
        }

        int getAvailableTokens() {
            return state.updateAndGet(current -> refill(current, clock.getAsLong())).tokens();
        }

        Instant getLastAccess() {
            return lastAccess;
        }

        Instant getResetTime() {
            // Time until bucket is full again
            int missing = capacity - state.get().tokens();
            if (missing <= 0) return Instant.now();
            long msUntilFull = (missing * 1000L) / refillRate;
            return Instant.now().plusMillis(msUntilFull);
        }

        private State refill(State current, long now) {
            long elapsed = now - current.lastRefill();
            if (elapsed <= 0) {
                return current;
            }
            long tokensToAdd = elapsed * refillRate / 1000;
            if (tokensToAdd == 0) {
                return current;
            }
            // A full bucket jumps to now, so idle time does not build up beyond capacity
            if (current.tokens() + tokensToAdd >= capacity) {
                return new State(capacity, now);
            }
            // Keep the time a partial token has earned: advance the clock only by the time
            // the added tokens cover
            return new State((int) (current.tokens() + tokensToAdd),
                current.lastRefill() + tokensToAdd * 1000L / refillRate);
        }

        /**
         * The balance and the refill clock, swapped together so that neither can change
         * without the other.
         */
        private record State(int tokens, long lastRefill) {
        }
    }
}
