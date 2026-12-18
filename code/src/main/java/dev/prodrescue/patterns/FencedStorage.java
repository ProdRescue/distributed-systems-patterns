package dev.prodrescue.patterns;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Demonstrates monotonic fencing tokens preventing stale lock holders
 * (for example after a long GC pause or network partition) from corrupting shared storage.
 */
public final class FencedStorage {

    public record LockLease(String ownerId, long fencingToken) {}

    public record StoredRecord(String value, long fencingToken, String writtenBy) {}

    public static final class StaleFencingTokenException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final long presentedToken;
        private final long highestAcceptedToken;

        public StaleFencingTokenException(String key, long presentedToken, long highestAcceptedToken) {
            super("Rejected stale write for key '" + key + "': presented token "
                    + presentedToken + " < highest accepted token " + highestAcceptedToken);
            this.presentedToken = presentedToken;
            this.highestAcceptedToken = highestAcceptedToken;
        }

        public long presentedToken() {
            return presentedToken;
        }

        public long highestAcceptedToken() {
            return highestAcceptedToken;
        }
    }

    /**
     * Minimal monotonic lock service that issues strictly increasing fencing tokens.
     */
    public static final class LockService {
        private final AtomicLong tokenSequence = new AtomicLong(0);

        public LockLease acquire(String ownerId) {
            Objects.requireNonNull(ownerId, "ownerId must not be null");
            if (ownerId.isBlank()) {
                throw new IllegalArgumentException("ownerId must not be blank");
            }
            return new LockLease(ownerId, tokenSequence.incrementAndGet());
        }
    }

    private final Map<String, StoredRecord> records = new HashMap<>();

    /**
     * Accepts a write only if the fencing token is greater than or equal to the
     * highest token previously accepted for that key.
     * Note: Allowing equal token permits the same active lease holder to perform
     * multiple sequential writes while still rejecting any older lease holder.
     */
    public synchronized StoredRecord write(String key, String value, LockLease lease) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(value, "value must not be null");
        Objects.requireNonNull(lease, "lease must not be null");
        if (lease.fencingToken() <= 0) {
            throw new IllegalArgumentException("fencingToken must be positive");
        }

        StoredRecord current = records.get(key);
        if (current != null && lease.fencingToken() < current.fencingToken()) {
            throw new StaleFencingTokenException(key, lease.fencingToken(), current.fencingToken());
        }

        StoredRecord updated = new StoredRecord(value, lease.fencingToken(), lease.ownerId());
        records.put(key, updated);
        return updated;
    }

    public synchronized Optional<StoredRecord> read(String key) {
        return Optional.ofNullable(records.get(key));
    }
}
