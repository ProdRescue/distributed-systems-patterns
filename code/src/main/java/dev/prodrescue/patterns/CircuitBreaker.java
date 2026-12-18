package dev.prodrescue.patterns;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Deterministic state-machine Circuit Breaker:
 * CLOSED -> OPEN (when consecutive failures reach failureThreshold)
 * OPEN -> HALF_OPEN (after openDuration elapses)
 * HALF_OPEN -> CLOSED (when consecutive probe successes reach halfOpenSuccessThreshold)
 * HALF_OPEN -> OPEN (immediately on any probe failure)
 */
public final class CircuitBreaker {

    public enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    public static final class CircuitOpenException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public CircuitOpenException(String message) {
            super(message);
        }
    }

    private final int failureThreshold;
    private final int halfOpenSuccessThreshold;
    private final int halfOpenMaxProbes;
    private final Duration openDuration;
    private final Clock clock;

    private State state = State.CLOSED;
    private int consecutiveFailures = 0;
    private int halfOpenSuccesses = 0;
    private int halfOpenInFlight = 0;
    private Instant openedAt = Instant.EPOCH;

    public CircuitBreaker(
            int failureThreshold,
            int halfOpenSuccessThreshold,
            Duration openDuration,
            Clock clock
    ) {
        if (failureThreshold <= 0) {
            throw new IllegalArgumentException("failureThreshold must be positive");
        }
        if (halfOpenSuccessThreshold <= 0) {
            throw new IllegalArgumentException("halfOpenSuccessThreshold must be positive");
        }
        Objects.requireNonNull(openDuration, "openDuration must not be null");
        if (openDuration.isZero() || openDuration.isNegative()) {
            throw new IllegalArgumentException("openDuration must be positive");
        }
        this.failureThreshold = failureThreshold;
        this.halfOpenSuccessThreshold = halfOpenSuccessThreshold;
        this.halfOpenMaxProbes = halfOpenSuccessThreshold;
        this.openDuration = openDuration;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public synchronized State currentState() {
        maybeTransitionToHalfOpen();
        return state;
    }

    public <T> T execute(Supplier<T> supplier) {
        Objects.requireNonNull(supplier, "supplier must not be null");
        boolean probePermit = acquirePermit();
        try {
            T result = supplier.get();
            recordSuccess(probePermit);
            return result;
        } catch (RuntimeException | Error ex) {
            recordFailure(probePermit);
            throw ex;
        }
    }

    private synchronized boolean acquirePermit() {
        maybeTransitionToHalfOpen();
        if (state == State.OPEN) {
            throw new CircuitOpenException("Circuit breaker is OPEN; failing fast");
        }
        if (state == State.HALF_OPEN) {
            if (halfOpenInFlight >= halfOpenMaxProbes) {
                throw new CircuitOpenException("Circuit breaker is HALF_OPEN; probe capacity full");
            }
            halfOpenInFlight++;
            return true;
        }
        return false;
    }

    private synchronized void recordSuccess(boolean probePermit) {
        if (probePermit && state == State.HALF_OPEN) {
            halfOpenInFlight = Math.max(0, halfOpenInFlight - 1);
            halfOpenSuccesses++;
            if (halfOpenSuccesses >= halfOpenSuccessThreshold) {
                state = State.CLOSED;
                consecutiveFailures = 0;
                halfOpenSuccesses = 0;
                halfOpenInFlight = 0;
            }
        } else if (state == State.CLOSED) {
            consecutiveFailures = 0;
        }
    }

    private synchronized void recordFailure(boolean probePermit) {
        if (probePermit && state == State.HALF_OPEN) {
            halfOpenInFlight = Math.max(0, halfOpenInFlight - 1);
            tripOpen();
            return;
        }
        if (state == State.CLOSED) {
            consecutiveFailures++;
            if (consecutiveFailures >= failureThreshold) {
                tripOpen();
            }
        }
    }

    private void tripOpen() {
        state = State.OPEN;
        openedAt = clock.instant();
        consecutiveFailures = 0;
        halfOpenSuccesses = 0;
        halfOpenInFlight = 0;
    }

    private void maybeTransitionToHalfOpen() {
        if (state == State.OPEN) {
            Instant now = clock.instant();
            if (!now.isBefore(openedAt.plus(openDuration))) {
                state = State.HALF_OPEN;
                halfOpenSuccesses = 0;
                halfOpenInFlight = 0;
            }
        }
    }
}
