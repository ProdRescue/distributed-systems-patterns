# 05. Distributed Locking and Fencing Tokens

A TTL-based distributed lock (such as Redis `SET key value NX PX 30000`) is safe only for **efficiency** (avoiding duplicate background work), never for **correctness** (preventing data corruption). Because distributed systems have unbounded pauses (JVM stop-the-world GC, VM live migration, kernel page faults, or asymmetric network partitions), a process can believe it still holds a lock long after the lease expired and another worker took over.

## When to Use

- Use a simple TTL lock **without** fencing only when occasional concurrent execution is harmless (for example, deduplicating a periodic cache refresh or metrics rollup).
- Use **monotonic fencing tokens** (or optimistic Compare-And-Swap / conditional writes) whenever concurrent writes would corrupt state (leader election writing to storage, billing runs, inventory allocation, job state transitions).

## Why TTL Locks Fail and How Fencing Tokens Fix It

```mermaid
sequenceDiagram
    participant Lock as Consensus Lock Service
    participant W1 as Worker 1
    participant W2 as Worker 2
    participant DB as Fenced Storage

    W1->>Lock: Acquire lease
    Lock-->>W1: Lease granted (token = 1)
    Note over W1: Stop-the-world GC pause (35s)<br/>Lease expires at 30s
    W2->>Lock: Acquire lease
    Lock-->>W2: Lease granted (token = 2)
    W2->>DB: Write(key, "balance=900", token=2)
    DB-->>W2: OK (highest_token = 2)
    Note over W1: GC ends; W1 thinks it holds lock
    W1->>DB: Write(key, "balance=1000", token=1)
    DB-->>W1: REJECTED (1 < 2: StaleFencingTokenException)
```

Notice where safety actually lives: **inside the storage layer**, not inside the lock service. The lock service only needs to issue strictly increasing monotonic tokens (backed by consensus such as etcd, ZooKeeper, or a database sequence). The storage engine rejects any write whose fencing token is smaller than the highest token already accepted for that resource.

## Compare-And-Swap (CAS) Alternative

If every writer already talks to the same database, you often do not need a separate distributed lock service at all. Use optimistic concurrency control:

```sql
UPDATE jobs
SET status = 'RUNNING',
    owner_id = :worker_id,
    version = version + 1
WHERE job_id = :job_id
  AND version = :expected_version;
```

If `UPDATE` affects 0 rows, another worker already modified the record. This pushes mutual exclusion directly into the database's ACID engine with zero extra infrastructure.

## Failure Modes

| Failure Mode | Production Symptom | Root Cause | Mitigation |
| :--- | :--- | :--- | :--- |
| Stale lock holder overwrites data | Silent lost updates during high GC or network partition | Storage layer accepts writes without checking a fencing token | Validate monotonic fencing tokens (or CAS version) on every write at the storage boundary |
| Split-brain on Redis failover | Two workers simultaneously hold the "same" lock | Redis primary crashes before replicating lock key to replica; replica is promoted | Use a consensus-backed store (etcd, ZooKeeper, Raft) for fencing tokens, or push mutual exclusion into the primary SQL database |
| Background lease renewal hazard | Dead or stuck worker keeps renewing its lock indefinitely | A separate heartbeat thread renews the TTL even while the main worker thread is deadlocked | Tie lease renewal to actual forward progress of the worker loop, not an independent daemon timer |
| Clock skew breaks TTL | Lock expires early or late across nodes | Relying on wall-clock timestamps (`System.currentTimeMillis()`) instead of monotonic clocks or server-side leases | Use server-side lease durations (etcd leases) and `System.nanoTime()` for local elapsed-time checks |
| Coarse-grained lock contention | Throughput collapses to 1 req/s across unrelated tenants | Single global lock key instead of per-entity lock keys | Partition lock keys by aggregate ID (for example, `lock:account:{id}`) |

## Subtle Edge Cases

1. **Same-lease multiple writes.** A single active leader holding `token = 42` often needs to perform several sequential writes during its lease. The storage check should reject `presentedToken < highestAcceptedToken` (strictly less), allowing `presentedToken == highestAcceptedToken` for the active holder while still blocking every older lease holder (`<= 41`).
2. **External systems that cannot check fencing tokens.** If you must call a third-party API that does not understand fencing tokens, combine an idempotency key derived from the business entity and state transition with a local database state check before the call.
3. **Lock release race.** Never release a lock with an unconditional `DELETE lock_key`. If your lease expired and Worker B now owns `lock_key`, an unconditional delete removes Worker B's lock. Always compare-and-delete using your unique owner token (for example, a Redis Lua script checking `GET key == owner_token` before `DEL`).

## Trade-offs

- **Consensus lock + fencing tokens:** Correct under pauses and partitions, works across heterogeneous storage backends, but requires the storage layer to store and check the token.
- **Database CAS / `SELECT ... FOR UPDATE`:** Zero extra infrastructure and strictly ACID, but couples coordination to the database connection pool and row-lock limits.

## Runnable Java 21 Implementation

See [`FencedStorage.java`](../code/src/main/java/dev/prodrescue/patterns/FencedStorage.java) and its tests in [`PatternsTest.java`](../code/src/test/java/dev/prodrescue/patterns/PatternsTest.java). It demonstrates a monotonic `LockService` issuing increasing fencing tokens and `FencedStorage` rejecting stale writes after a simulated GC pause while preserving per-key isolation.

For Redis production failure modes including failover split-brain, hot keys, and eviction surprises, see the [Redis Production Debugging Field Guide](https://devrimozcay.gumroad.com/l/hrqvq?utm_source=github&utm_medium=readme&utm_campaign=distributed-systems-patterns).
