package dev.prodrescue.patterns;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Deterministic, clock-injected Token Bucket rate limiter.
 * Refills continuously based on elapsed nanoseconds up to maxCapacity.
 */
public final class TokenBucketLimiter {

    private final double maxCapacity;
    private final double refillTokensPerSecond;
    private final Clock clock;

    private double availableTokens;
    private Instant lastRefillAt;

    public TokenBucketLimiter(double maxCapacity, double refillTokensPerSecond, Clock clock) {
        if (maxCapacity <= 0.0 || Double.isNaN(maxCapacity) || Double.isInfinite(maxCapacity)) {
            throw new IllegalArgumentException("maxCapacity must be a positive finite number");
        }
        if (refillTokensPerSecond <= 0.0 || Double.isNaN(refillTokensPerSecond) || Double.isInfinite(refillTokensPerSecond)) {
            throw new IllegalArgumentException("refillTokensPerSecond must be a positive finite number");
        }
        this.maxCapacity = maxCapacity;
        this.refillTokensPerSecond = refillTokensPerSecond;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.availableTokens = maxCapacity;
        this.lastRefillAt = clock.instant();
    }

    public synchronized boolean tryAcquire() {
        return tryAcquire(1.0);
    }

    public synchronized boolean tryAcquire(double permits) {
        if (permits <= 0.0 || Double.isNaN(permits) || Double.isInfinite(permits)) {
            throw new IllegalArgumentException("permits must be a positive finite number");
        }
        if (permits > maxCapacity) {
            return false;
        }
        refill();
        if (availableTokens >= permits) {
            availableTokens -= permits;
            return true;
        }
        return false;
    }

    public synchronized double availableTokens() {
        refill();
        return availableTokens;
    }

    private void refill() {
        Instant now = clock.instant();
        Duration elapsed = Duration.between(lastRefillAt, now);
        if (elapsed.isZero() || elapsed.isNegative()) {
            return;
        }
        double elapsedSeconds = elapsed.toNanos() / 1_000_000_000.0;
        double added = elapsedSeconds * refillTokensPerSecond;
        if (added > 0.0) {
            availableTokens = Math.min(maxCapacity, availableTokens + added);
            lastRefillAt = now;
        }
    }
}
