# 02. Transactional Outbox and Change Data Capture (CDC)

When a service writes to its database and publishes an event to Kafka, RabbitMQ, or SNS in two separate calls, you have a dual-write bug. No matter which order you run those two calls in, a crash or network blip between them leaves your database and downstream consumers permanently out of sync.

## When to Use

Use the Transactional Outbox pattern whenever a local database mutation must reliably trigger an asynchronous event, webhook, search index update, or cross-service workflow.

Skip it if losing occasional events is acceptable (for example, best-effort analytics beacons or non-critical cache invalidation hints with short TTLs).

## Architecture: Polling Publisher vs. Log-Based CDC

Both approaches write the business state and the outbox event row in a single local ACID transaction. They differ in how the event leaves the database.

```mermaid
flowchart LR
    App[Order Service] --> TX{Single ACID DB Transaction}
    TX --> Biz[(orders table)]
    TX --> Out[(outbox_events table)]
    Out -->|Option A: Polling Relay| Poller[Relay Worker]
    Out -->|Option B: WAL / Binlog| CDC[Debezium CDC Connector]
    Poller --> Broker[(Kafka / Event Bus)]
    CDC --> Broker
    Broker --> Consumer[Idempotent Consumer]
```

### Option A: Polling Publisher

A background worker runs `SELECT ... FROM outbox_events WHERE published_at IS NULL ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED`, publishes to the broker, and updates `published_at`.

- **Pros:** Zero extra infrastructure. Easy to reason about and deploy in small fleets.
- **Cons:** Adds read/write load to the primary database, creates polling latency (typically 100 ms to 2 s), and can cause MVCC dead-tuple bloat in PostgreSQL if rows are updated in place instead of deleted or partitioned.

### Option B: Transaction Log Tailing (Debezium CDC)

Debezium reads the PostgreSQL Write-Ahead Log (WAL) or MySQL binlog and streams inserted outbox rows directly to Kafka.

- **Pros:** Sub-second latency, no polling queries against the primary DB, and you can immediately delete the outbox row inside the same transaction (or run a fast periodic purge) because the WAL already captured the insert.
- **Cons:** Adds operational surface area (Kafka Connect, replication slots, WAL disk retention monitoring). A stalled Debezium connector can hold a PostgreSQL replication slot open until the primary runs out of disk space.

## Failure Modes

| Failure Mode | Production Symptom | Root Cause | Mitigation |
| :--- | :--- | :--- | :--- |
| Broker ack timeout after publish | Downstream receives duplicate events | Publisher crashes after Kafka commits the message but before marking the outbox row published | Accept at-least-once delivery; require idempotent consumers keyed by `event_id` |
| Out-of-order aggregate events | Consumer applies `OrderCancelled` before `OrderCreated` | Multiple polling workers process rows for the same aggregate concurrently or publish to different partitions | Partition Kafka topics by `aggregate_id` and process or sequence per aggregate |
| Poison pill row blocks relay | Outbox lag grows monotonically; healthy events stop flowing | One malformed event exceeds broker max message size or fails serialization, crashing the relay loop | Catch deterministic serialization errors, move row to a dead-letter outbox table with alert, continue batch |
| WAL disk exhaustion (CDC) | Primary database goes read-only or crashes | Debezium connector stopped while PostgreSQL replication slot remained active | Set `max_slot_wal_keep_size` in PostgreSQL and alert on replication slot lag bytes |
| Outbox table bloat (Polling) | Polling query slows from 5 ms to 3,000 ms over weeks | High churn of `INSERT` + `UPDATE published_at` causes index bloat and autovacuum lag | Use partial index `WHERE published_at IS NULL`, delete published rows in batches, or use daily partitions |

## Subtle Edge Cases

1. **Snapshot isolation gap with auto-increment IDs.** In PostgreSQL, Transaction 1 can acquire `id = 100` and commit 50 ms after Transaction 2 commits `id = 101`. If a polling relay tracks a high-watermark `WHERE id > last_seen_id`, it will see `101`, advance the watermark to `101`, and permanently skip `100`. Always track unpublished rows with `published_at IS NULL` (or a status column), never a monotonic ID cursor alone.
2. **Schema evolution.** Outbox payloads sit in the database and broker during rolling deployments. Include `schema_version` and `event_type` columns alongside the JSON or Avro payload so consumers can handle mixed versions cleanly.
3. **Outbox transactions holding locks too long.** Keep the outbox insert lightweight. Serialize the event payload in application memory before opening the database transaction if serialization touches external services.

## Trade-offs

| Dimension | Polling Relay | Log-Based CDC (Debezium) |
| :--- | :--- | :--- |
| Operational complexity | Low (runs inside existing service or worker) | Medium to High (Kafka Connect + replication slots) |
| End-to-end latency | 100 ms to 2 s | 10 ms to 100 ms |
| Primary DB overhead | Polling queries + row updates | Minimal query load, WAL retention risk |
| Best fit | Low to medium throughput (< 500 events/s) | High throughput or strict low-latency event streams |

For diagnosing PostgreSQL autovacuum lag, WAL bloat, and query plan regressions on high-churn outbox tables, see the [SQL Performance Tuning Playbook](https://devrimozcay.gumroad.com/l/dbglfz?utm_source=github&utm_medium=readme&utm_campaign=distributed-systems-patterns).
