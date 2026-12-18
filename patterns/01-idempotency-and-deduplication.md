# 01. Idempotency and Deduplication

Network timeouts do not tell the caller whether a write succeeded or failed. A client that retries a payment charge, ledger transfer, or order creation after a 504 Gateway Timeout will execute the mutation twice unless the server treats repeated deliveries of the same logical intent as a single state transition.

## When to Use

Use idempotency keys on every non-idempotent write API exposed over an unreliable network: payments, ledger postings, inventory reservations, webhook consumers, and async job queues.

Skip key-based deduplication when the operation is already naturally idempotent (for example, `PUT /users/{id}/email` with a version check, or `DELETE /sessions/{id}`) and no side effects like emails or ledger rows are triggered per call.

## Request Lifecycle

The server must bind the idempotency record creation and the business state transition together, or guard the execution with an explicit `IN_FLIGHT` state before touching downstream systems.

```mermaid
sequenceDiagram
    participant Client
    participant API as Payment API
    participant Store as Idempotency Store
    participant Ledger as Ledger DB

    Client->>API: POST /charges (Idempotency-Key: k1, payload)
    API->>Store: Atomic reserve(k1, sha256(payload), IN_FLIGHT)
    alt Key not present
        Store-->>API: Reserved
        API->>Ledger: Commit charge + mark k1 COMPLETED (same DB tx)
        Ledger-->>API: Committed (charge_id=ch_91)
        API-->>Client: 201 Created (ch_91)
    else Key exists (COMPLETED, same payload hash)
        Store-->>API: Cached response (ch_91)
        API-->>Client: 201 Created (ch_91, replayed)
    else Key exists (IN_FLIGHT, same payload hash)
        Store-->>API: Conflict
        API-->>Client: 409 Conflict (Retry-After)
    else Key exists (different payload hash)
        Store-->>API: Hash mismatch
        API-->>Client: 422 Unprocessable Entity
    end
```

## Atomic Lock and State Transition

The most common production bug is a check-then-act race:

1. Request A checks `SELECT * FROM idempotency_keys WHERE key = ?` and gets zero rows.
2. Request B (a fast client retry) runs the same `SELECT` 2 ms later and also gets zero rows.
3. Both requests charge the card and insert two rows.

Fix this by using the database unique constraint as the lock:

```sql
INSERT INTO idempotency_keys (key, payload_hash, status, expires_at)
VALUES (:key, :hash, 'IN_FLIGHT', NOW() + INTERVAL '24 hours')
ON CONFLICT (key) DO NOTHING;
```

If `INSERT` affects 0 rows, the caller reads the existing row and branches on `payload_hash` and `status`. If the business mutation lives in the same relational database, update `status = 'COMPLETED'` and save the serialized response inside the same transaction as the business write.

## Failure Modes

| Failure Mode | Production Symptom | Root Cause | Mitigation |
| :--- | :--- | :--- | :--- |
| Check-then-act race | Double charges on double-click or aggressive load balancer retry | `SELECT` before `INSERT` without a unique constraint | Use `INSERT ... ON CONFLICT DO NOTHING` or `SELECT ... FOR UPDATE` |
| Zombie `IN_FLIGHT` lock | Client retries forever receiving 409 Conflict | Worker crashed or OOM-killed after reserving key, before updating status | Attach a short lease timeout to `IN_FLIGHT` rows or use a DB transaction that rolls back on disconnect |
| Key reuse with mutated body | Silent data corruption: client gets an old response for a new amount | Server ignored payload fingerprint and matched only on key | Store `SHA-256` of canonical request body; return `422` on mismatch |
| External side effect split-brain | Card charged at Stripe, local DB commit fails, retry charges card again | Local DB transaction cannot span a third-party HTTP API | Propagate the same idempotency key to the downstream provider (Stripe, Adyen, bank rail) |
| Unbounded table growth | Slow index inserts, autovacuum lag, disk exhaustion | Idempotency rows retained forever without partitioning | Partition by creation date and drop old partitions after the business retry window (typically 24 to 72 hours) |

## Subtle Edge Cases

1. **Failure classification matters.** If a handler throws a validation error (400), do not store a permanent `COMPLETED` response if the client might fix a transient header, or do store it only for deterministic 4xx responses while releasing the lock on 5xx errors so the client can safely retry.
2. **Response serialization drift.** Storing raw JSON bytes of the HTTP response avoids schema breakage when your DTO changes between the first request and a retry 10 minutes later.
3. **Consumer-side deduplication on Kafka or SQS.** Message brokers guarantee at-least-once delivery. Consumers should persist `(consumer_group, message_id)` in the same database transaction as the projection update. If you only deduplicate in Redis with a short TTL, a consumer rebalance or replay from an older offset will re-apply events.

## Trade-offs

- **Same-database idempotency table:** Strongest consistency because the key update commits atomically with the business row. Costs extra write IOPS and table bloat on the primary database.
- **Dedicated Redis store:** Low latency and automatic TTL expiration, but introduces a dual-write gap between Redis and the primary database unless the database itself also enforces a unique business constraint (such as `UNIQUE(order_id, attempt_seq)`).

## Runnable Java 21 Implementation

See [`IdempotencyStore.java`](../code/src/main/java/dev/prodrescue/patterns/IdempotencyStore.java) and its tests in [`PatternsTest.java`](../code/src/test/java/dev/prodrescue/patterns/PatternsTest.java). It demonstrates atomic in-flight reservation, completed response replay, payload hash mismatch rejection, failure cleanup, and TTL expiration.

For deeper database lock and PostgreSQL debugging patterns around high-contention idempotency tables, see [PostgreSQL Production Debugging](https://devrimozcay.gumroad.com/l/pwjrlt?utm_source=github&utm_medium=readme&utm_campaign=distributed-systems-patterns).
