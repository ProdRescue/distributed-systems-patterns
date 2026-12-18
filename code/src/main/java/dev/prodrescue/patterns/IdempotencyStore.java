package dev.prodrescue.patterns;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Thread-safe idempotency store supporting:
 * 1. Atomic in-flight reservation (prevents concurrent duplicate execution).
 * 2. Completed response replay within TTL.
 * 3. Payload fingerprint verification (rejects key reuse with different payload).
 * 4. Recovery after handler failure (releases reservation so caller can retry).
 */
public final class IdempotencyStore<T> {

    public enum Status {
        IN_FLIGHT,
        COMPLETED
    }

    public enum Outcome {
        EXECUTED,
        REPLAYED
    }

    public record ExecutionResult<T>(Outcome outcome, T response) {}

    public static final class InFlightConflictException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public InFlightConflictException(String key) {
            super("Request with idempotency key is currently in flight: " + key);
        }
    }

    public static final class PayloadMismatchException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public PayloadMismatchException(String key) {
            super("Idempotency key reused with a different request payload: " + key);
        }
    }

    private record Entry<T>(
            Status status,
            String payloadHash,
            T response,
            Instant expiresAt
    ) {
        boolean isExpired(Instant now) {
            return !now.isBefore(expiresAt);
        }
    }

    private final ConcurrentHashMap<String, Entry<T>> entries = new ConcurrentHashMap<>();
    private final Clock clock;
    private final Duration ttl;

    public IdempotencyStore(Clock clock, Duration ttl) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.ttl = Objects.requireNonNull(ttl, "ttl must not be null");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
    }

    public ExecutionResult<T> execute(String key, String rawPayload, Supplier<T> action) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(rawPayload, "rawPayload must not be null");
        Objects.requireNonNull(action, "action must not be null");
        if (key.isBlank()) {
            throw new IllegalArgumentException("key must not be blank");
        }

        String payloadHash = sha256(rawPayload);
        Instant now = clock.instant();
        Entry<T> reservation = new Entry<>(Status.IN_FLIGHT, payloadHash, null, now.plus(ttl));

        // Atomically inspect existing state or reserve the key as IN_FLIGHT.
        final Entry<T>[] observed = createArray();
        entries.compute(key, (k, existing) -> {
            if (existing != null && !existing.isExpired(now)) {
                observed[0] = existing;
                return existing;
            }
            return reservation;
        });

        Entry<T> existing = observed[0];
        if (existing != null) {
            if (!existing.payloadHash().equals(payloadHash)) {
                throw new PayloadMismatchException(key);
            }
            if (existing.status() == Status.IN_FLIGHT) {
                throw new InFlightConflictException(key);
            }
            return new ExecutionResult<>(Outcome.REPLAYED, existing.response());
        }

        try {
            T result = action.get();
            Instant completedAt = clock.instant();
            Entry<T> completed = new Entry<>(Status.COMPLETED, payloadHash, result, completedAt.plus(ttl));
            entries.replace(key, reservation, completed);
            return new ExecutionResult<>(Outcome.EXECUTED, result);
        } catch (RuntimeException | Error ex) {
            // Release reservation on failure so a safe retry can proceed.
            entries.remove(key, reservation);
            throw ex;
        }
    }

    public int purgeExpired() {
        Instant now = clock.instant();
        int[] removed = {0};
        entries.forEach((k, v) -> {
            if (v.isExpired(now) && entries.remove(k, v)) {
                removed[0]++;
            }
        });
        return removed[0];
    }

    public int size() {
        return entries.size();
    }

    @SuppressWarnings("unchecked")
    private Entry<T>[] createArray() {
        return (Entry<T>[]) new Entry<?>[1];
    }

    private static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
