package dev.prodrescue.patterns;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Standalone Java 21 test runner for all distributed systems pattern implementations.
 * Zero external dependencies. Exits with code 0 only if all tests pass.
 */
public final class PatternsTest {

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        run("idempotency_executesOnceAndReplaysCompletedResponse", PatternsTest::idempotencyExecutesOnceAndReplays);
        run("idempotency_rejectsKeyReuseWithDifferentPayload", PatternsTest::idempotencyRejectsPayloadMismatch);
        run("idempotency_rejectsConcurrentInFlightDuplicate", PatternsTest::idempotencyRejectsConcurrentInFlight);
        run("idempotency_releasesReservationAfterHandlerFailure", PatternsTest::idempotencyReleasesOnFailure);
        run("idempotency_allowsReExecutionAfterTtlExpiry", PatternsTest::idempotencyAllowsAfterTtlExpiry);

        run("circuitBreaker_tripsOpenAtFailureThreshold", PatternsTest::circuitBreakerTripsOpen);
        run("circuitBreaker_resetsFailureCountOnSuccessInClosedState", PatternsTest::circuitBreakerResetsCountOnSuccess);
        run("circuitBreaker_transitionsOpenToHalfOpenToClosed", PatternsTest::circuitBreakerRecoveryFlow);
        run("circuitBreaker_reopensImmediatelyOnHalfOpenFailure", PatternsTest::circuitBreakerHalfOpenFailureReopens);
        run("circuitBreaker_boundsConcurrentProbesInHalfOpen", PatternsTest::circuitBreakerBoundsHalfOpenProbes);

        run("tokenBucket_allowsBurstUpToCapacityThenRejects", PatternsTest::tokenBucketAllowsBurst);
        run("tokenBucket_refillsDeterministicallyOverTime", PatternsTest::tokenBucketRefillsOverTime);
        run("tokenBucket_capsRefillAtMaxCapacity", PatternsTest::tokenBucketCapsAtMaxCapacity);
        run("tokenBucket_supportsWeightedPermitsAndRejectsOversizedRequest", PatternsTest::tokenBucketWeightedPermits);

        run("fencedStorage_rejectsStaleLockHolderAfterGcPause", PatternsTest::fencedStorageRejectsStaleWriter);
        run("fencedStorage_allowsMultipleWritesFromCurrentLeaseHolder", PatternsTest::fencedStorageAllowsSameLeaseWrites);
        run("fencedStorage_tracksHighestTokenIndependentlyPerKey", PatternsTest::fencedStoragePerKeyIsolation);
        run("fencedStorage_rejectsNonPositiveFencingToken", PatternsTest::fencedStorageRejectsInvalidToken);

        System.out.println();
        System.out.printf("Results: %d passed, %d failed, %d total%n", passed, failed, passed + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void run(String name, Runnable test) {
        try {
            test.run();
            passed++;
            System.out.println("PASS  " + name);
        } catch (Throwable t) {
            failed++;
            System.err.println("FAIL  " + name + " -> " + t);
            t.printStackTrace(System.err);
        }
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertFalse(boolean condition, String message) {
        if (condition) {
            throw new AssertionError(message);
        }
    }

    private static <T extends Throwable> T assertThrows(Class<T> expectedType, Runnable runnable) {
        try {
            runnable.run();
        } catch (Throwable t) {
            if (expectedType.isInstance(t)) {
                return expectedType.cast(t);
            }
            throw new AssertionError("Expected " + expectedType.getSimpleName() + " but got " + t.getClass().getSimpleName(), t);
        }
        throw new AssertionError("Expected " + expectedType.getSimpleName() + " but nothing was thrown");
    }

    // --- IdempotencyStore tests ---

    private static void idempotencyExecutesOnceAndReplays() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        IdempotencyStore<String> store = new IdempotencyStore<>(clock, Duration.ofMinutes(10));
        AtomicInteger calls = new AtomicInteger(0);

        var first = store.execute("order-101", "{\"amount\":5000}", () -> "txn-" + calls.incrementAndGet());
        var second = store.execute("order-101", "{\"amount\":5000}", () -> "txn-" + calls.incrementAndGet());

        assertEquals(IdempotencyStore.Outcome.EXECUTED, first.outcome(), "First call should execute");
        assertEquals("txn-1", first.response(), "First response mismatch");
        assertEquals(IdempotencyStore.Outcome.REPLAYED, second.outcome(), "Second call should replay");
        assertEquals("txn-1", second.response(), "Replayed response must match first");
        assertEquals(1, calls.get(), "Underlying action must run only once");
    }

    private static void idempotencyRejectsPayloadMismatch() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        IdempotencyStore<String> store = new IdempotencyStore<>(clock, Duration.ofMinutes(10));

        store.execute("order-102", "{\"amount\":5000}", () -> "ok");
        assertThrows(IdempotencyStore.PayloadMismatchException.class, () ->
                store.execute("order-102", "{\"amount\":9999}", () -> "should-not-run"));
    }

    private static void idempotencyRejectsConcurrentInFlight() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        IdempotencyStore<String> store = new IdempotencyStore<>(clock, Duration.ofMinutes(10));

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<IdempotencyStore.ExecutionResult<String>> firstFuture = pool.submit(() ->
                    store.execute("order-103", "{\"amount\":2500}", () -> {
                        entered.countDown();
                        try {
                            assertTrue(release.await(5, TimeUnit.SECONDS), "Release latch timed out");
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                        return "committed";
                    }));

            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS), "First worker did not enter action");
                assertThrows(IdempotencyStore.InFlightConflictException.class, () ->
                        store.execute("order-103", "{\"amount\":2500}", () -> "duplicate"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            } finally {
                release.countDown();
            }

            try {
                var result = firstFuture.get(5, TimeUnit.SECONDS);
                assertEquals("committed", result.response(), "First call should commit cleanly");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    private static void idempotencyReleasesOnFailure() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        IdempotencyStore<String> store = new IdempotencyStore<>(clock, Duration.ofMinutes(10));

        assertThrows(IllegalStateException.class, () ->
                store.execute("order-104", "{\"amount\":1200}", () -> {
                    throw new IllegalStateException("downstream timeout");
                }));

        var retry = store.execute("order-104", "{\"amount\":1200}", () -> "recovered");
        assertEquals(IdempotencyStore.Outcome.EXECUTED, retry.outcome(), "Retry after failure must execute");
        assertEquals("recovered", retry.response(), "Retry response mismatch");
    }

    private static void idempotencyAllowsAfterTtlExpiry() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        IdempotencyStore<String> store = new IdempotencyStore<>(clock, Duration.ofSeconds(60));

        var first = store.execute("order-105", "{\"step\":1}", () -> "v1");
        assertEquals("v1", first.response(), "First response mismatch");

        clock.advance(Duration.ofSeconds(61));
        int purged = store.purgeExpired();
        assertEquals(1, purged, "Expired entry should be purged");
        assertEquals(0, store.size(), "Store should be empty after purge");

        var second = store.execute("order-105", "{\"step\":2}", () -> "v2");
        assertEquals(IdempotencyStore.Outcome.EXECUTED, second.outcome(), "Post-TTL call should execute fresh");
        assertEquals("v2", second.response(), "Post-TTL response mismatch");
    }

    // --- CircuitBreaker tests ---

    private static void circuitBreakerTripsOpen() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        CircuitBreaker cb = new CircuitBreaker(3, 2, Duration.ofSeconds(30), clock);

        for (int i = 0; i < 3; i++) {
            assertThrows(RuntimeException.class, () -> cb.execute(() -> {
                throw new RuntimeException("boom");
            }));
        }

        assertEquals(CircuitBreaker.State.OPEN, cb.currentState(), "Breaker must be OPEN after 3 failures");
        assertThrows(CircuitBreaker.CircuitOpenException.class, () -> cb.execute(() -> "fast-fail"));
    }

    private static void circuitBreakerResetsCountOnSuccess() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        CircuitBreaker cb = new CircuitBreaker(3, 1, Duration.ofSeconds(30), clock);

        for (int i = 0; i < 2; i++) {
            assertThrows(RuntimeException.class, () -> cb.execute(() -> {
                throw new RuntimeException("transient");
            }));
        }
        assertEquals("ok", cb.execute(() -> "ok"), "Success should pass");

        for (int i = 0; i < 2; i++) {
            assertThrows(RuntimeException.class, () -> cb.execute(() -> {
                throw new RuntimeException("transient");
            }));
        }
        assertEquals(CircuitBreaker.State.CLOSED, cb.currentState(), "Breaker should remain CLOSED after reset");
    }

    private static void circuitBreakerRecoveryFlow() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        CircuitBreaker cb = new CircuitBreaker(2, 2, Duration.ofSeconds(15), clock);

        for (int i = 0; i < 2; i++) {
            assertThrows(RuntimeException.class, () -> cb.execute(() -> {
                throw new RuntimeException("outage");
            }));
        }
        assertEquals(CircuitBreaker.State.OPEN, cb.currentState(), "Must be OPEN");

        clock.advance(Duration.ofSeconds(14));
        assertEquals(CircuitBreaker.State.OPEN, cb.currentState(), "Must still be OPEN before cooldown ends");

        clock.advance(Duration.ofSeconds(1));
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.currentState(), "Must transition to HALF_OPEN");

        assertEquals("probe-1", cb.execute(() -> "probe-1"), "First probe should succeed");
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.currentState(), "Need 2 successes to close");

        assertEquals("probe-2", cb.execute(() -> "probe-2"), "Second probe should succeed");
        assertEquals(CircuitBreaker.State.CLOSED, cb.currentState(), "Must close after 2 probe successes");
    }

    private static void circuitBreakerHalfOpenFailureReopens() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        CircuitBreaker cb = new CircuitBreaker(1, 2, Duration.ofSeconds(10), clock);

        assertThrows(RuntimeException.class, () -> cb.execute(() -> {
            throw new RuntimeException("fail");
        }));
        clock.advance(Duration.ofSeconds(10));
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.currentState(), "Must be HALF_OPEN");

        assertThrows(RuntimeException.class, () -> cb.execute(() -> {
            throw new RuntimeException("still broken");
        }));
        assertEquals(CircuitBreaker.State.OPEN, cb.currentState(), "Failed probe must immediately reopen breaker");

        clock.advance(Duration.ofSeconds(9));
        assertEquals(CircuitBreaker.State.OPEN, cb.currentState(), "New cooldown must apply from reopen time");
    }

    private static void circuitBreakerBoundsHalfOpenProbes() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        CircuitBreaker cb = new CircuitBreaker(1, 1, Duration.ofSeconds(5), clock);

        assertThrows(RuntimeException.class, () -> cb.execute(() -> {
            throw new RuntimeException("fail");
        }));
        clock.advance(Duration.ofSeconds(5));

        CountDownLatch probeEntered = new CountDownLatch(1);
        CountDownLatch probeRelease = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<String> probeFuture = pool.submit(() -> cb.execute(() -> {
                probeEntered.countDown();
                try {
                    assertTrue(probeRelease.await(5, TimeUnit.SECONDS), "Probe release timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                return "healthy";
            }));

            try {
                assertTrue(probeEntered.await(5, TimeUnit.SECONDS), "Probe did not start");
                assertThrows(CircuitBreaker.CircuitOpenException.class, () -> cb.execute(() -> "excess-probe"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            } finally {
                probeRelease.countDown();
            }

            try {
                assertEquals("healthy", probeFuture.get(5, TimeUnit.SECONDS), "Probe should finish");
                assertEquals(CircuitBreaker.State.CLOSED, cb.currentState(), "Breaker should close after probe");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    // --- TokenBucketLimiter tests ---

    private static void tokenBucketAllowsBurst() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        TokenBucketLimiter limiter = new TokenBucketLimiter(3.0, 1.0, clock);

        assertTrue(limiter.tryAcquire(), "Token 1 should succeed");
        assertTrue(limiter.tryAcquire(), "Token 2 should succeed");
        assertTrue(limiter.tryAcquire(), "Token 3 should succeed");
        assertFalse(limiter.tryAcquire(), "Token 4 should be rejected when empty");
    }

    private static void tokenBucketRefillsOverTime() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        TokenBucketLimiter limiter = new TokenBucketLimiter(2.0, 2.0, clock);

        assertTrue(limiter.tryAcquire(), "Drain 1");
        assertTrue(limiter.tryAcquire(), "Drain 2");
        assertFalse(limiter.tryAcquire(), "Should be empty");

        clock.advance(Duration.ofMillis(500));
        assertTrue(limiter.tryAcquire(), "Half second at 2 tokens/s yields 1 token");
        assertFalse(limiter.tryAcquire(), "Second acquire should fail immediately");
    }

    private static void tokenBucketCapsAtMaxCapacity() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        TokenBucketLimiter limiter = new TokenBucketLimiter(5.0, 10.0, clock);

        assertTrue(limiter.tryAcquire(5.0), "Drain full capacity");
        clock.advance(Duration.ofSeconds(60));
        assertEquals(5.0, limiter.availableTokens(), "Tokens must never exceed maxCapacity");
    }

    private static void tokenBucketWeightedPermits() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        TokenBucketLimiter limiter = new TokenBucketLimiter(10.0, 5.0, clock);

        assertTrue(limiter.tryAcquire(6.0), "Weighted request of 6 should succeed");
        assertFalse(limiter.tryAcquire(5.0), "Only 4 tokens remain, so 5 must fail");
        assertTrue(limiter.tryAcquire(4.0), "Remaining 4 tokens should succeed");
        assertFalse(limiter.tryAcquire(11.0), "Request larger than maxCapacity must always fail");
    }

    // --- FencedStorage tests ---

    private static void fencedStorageRejectsStaleWriter() {
        FencedStorage.LockService locks = new FencedStorage.LockService();
        FencedStorage storage = new FencedStorage();

        // Worker A acquires lease with token 1, then pauses (e.g., long GC pause).
        FencedStorage.LockLease workerALease = locks.acquire("worker-a");
        // Lease expires; Worker B acquires lease with token 2 and writes.
        FencedStorage.LockLease workerBLease = locks.acquire("worker-b");
        storage.write("account:42", "balance=900", workerBLease);

        // Worker A wakes up and attempts a stale write with token 1.
        var ex = assertThrows(FencedStorage.StaleFencingTokenException.class, () ->
                storage.write("account:42", "balance=1000", workerALease));

        assertEquals(1L, ex.presentedToken(), "Stale token should be 1");
        assertEquals(2L, ex.highestAcceptedToken(), "Highest accepted token should be 2");
        assertEquals("balance=900", storage.read("account:42").orElseThrow().value(),
                "Storage value must remain untouched by stale writer");
    }

    private static void fencedStorageAllowsSameLeaseWrites() {
        FencedStorage.LockService locks = new FencedStorage.LockService();
        FencedStorage storage = new FencedStorage();

        FencedStorage.LockLease lease = locks.acquire("worker-a");
        storage.write("job:7", "RUNNING", lease);
        storage.write("job:7", "COMPLETED", lease);

        var rec = storage.read("job:7").orElseThrow();
        assertEquals("COMPLETED", rec.value(), "Same lease holder should be able to update state");
        assertEquals(lease.fencingToken(), rec.fencingToken(), "Fencing token mismatch");
    }

    private static void fencedStoragePerKeyIsolation() {
        FencedStorage.LockService locks = new FencedStorage.LockService();
        FencedStorage storage = new FencedStorage();

        FencedStorage.LockLease lease1 = locks.acquire("worker-1");
        FencedStorage.LockLease lease2 = locks.acquire("worker-2");

        storage.write("key-a", "v2", lease2);
        storage.write("key-b", "v1", lease1);

        assertEquals("v2", storage.read("key-a").orElseThrow().value(), "key-a value mismatch");
        assertEquals("v1", storage.read("key-b").orElseThrow().value(), "key-b value mismatch");
    }

    private static void fencedStorageRejectsInvalidToken() {
        FencedStorage storage = new FencedStorage();
        FencedStorage.LockLease badLease = new FencedStorage.LockLease("worker-x", 0L);

        assertThrows(IllegalArgumentException.class, () ->
                storage.write("key-z", "bad", badLease));
    }
}
