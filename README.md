# Distributed Systems Patterns for Senior and Staff Engineers

Production reference for backend engineers designing fault-tolerant distributed systems: deep-dive pattern guides, failure-mode tables, Mermaid architecture diagrams, and standalone, tested Java 21 implementations with zero external dependencies.

Every pattern focuses on what actually breaks under network partitions, GC pauses, slow dependencies, and traffic spikes, rather than textbook happy paths.

## Who This Is For

- Senior and Staff Backend Engineers reviewing RFCs, designing payment or order workflows, and hardening high-throughput services.
- Engineers preparing for Staff-level system design interviews where reliability, consistency, and failure-mode follow-up questions decide the round.

## Pattern Catalog

| # | Pattern | Core Production Problem Solved | Runnable Java 21 Demo |
| :--- | :--- | :--- | :--- |
| 01 | [Idempotency and Deduplication](patterns/01-idempotency-and-deduplication.md) | Preventing duplicate writes and double charges across network retries and concurrent requests | [`IdempotencyStore.java`](code/src/main/java/dev/prodrescue/patterns/IdempotencyStore.java) |
| 02 | [Transactional Outbox and CDC](patterns/02-transactional-outbox-and-cdc.md) | Eliminating dual-write inconsistency between relational databases and event brokers | Architecture + SQL + CDC trade-offs |
| 03 | [Sagas and Compensating Transactions](patterns/03-saga-and-compensating-transactions.md) | Coordinating multi-service workflows without distributed 2PC locks | Orchestration state machine + pivot rules |
| 04 | [Retries, Backoff, and Circuit Breakers](patterns/04-retries-backoff-and-circuit-breakers.md) | Stopping retry storms, timeout inversions, and cascading failures across service hops | [`CircuitBreaker.java`](code/src/main/java/dev/prodrescue/patterns/CircuitBreaker.java) |
| 05 | [Distributed Locking and Fencing Tokens](patterns/05-distributed-locking-and-fencing-tokens.md) | Blocking stale lock holders after GC pauses or network partitions from corrupting storage | [`FencedStorage.java`](code/src/main/java/dev/prodrescue/patterns/FencedStorage.java) |
| 06 | [Backpressure and Rate Limiting](patterns/06-backpressure-and-rate-limiting.md) | Preventing unbounded queue collapse, noisy neighbors, and latency death under overload | [`TokenBucketLimiter.java`](code/src/main/java/dev/prodrescue/patterns/TokenBucketLimiter.java) |

## End-to-End Reliability Flow

In production, these patterns compose together. A write enters through a rate limiter and idempotency guard, commits business state and an outbox row in one database transaction, streams to a broker via CDC or a relay, and gets processed by an idempotent consumer that calls downstream dependencies behind a circuit breaker.

```mermaid
flowchart LR
    Client[Client Request] --> RL[Token Bucket<br/>Rate Limiter]
    RL --> Idem[Idempotency Guard]
    Idem --> TX{Single DB Transaction}
    TX --> Biz[(Business State)]
    TX --> Out[(Outbox Table)]
    Out -->|CDC / Relay| Broker[(Kafka / Event Bus)]
    Broker --> Cons[Idempotent Consumer]
    Cons --> CB[Circuit Breaker +<br/>Retry Budget]
    CB --> Down[Downstream Service]
```

## Running the Java 21 Pattern Tests

All implementations under [`code/`](code/src/main/java/dev/prodrescue/patterns) use pure Java 21 with zero Maven or Gradle dependencies and compile cleanly with `-Xlint:all -Werror`.

### Prerequisites

- JDK 21 (`java -version` and `javac -version`)

### Run Locally

```bash
./run-tests.sh
```

The test runner compiles all four implementations and executes 18 deterministic unit tests in [`PatternsTest.java`](code/src/test/java/dev/prodrescue/patterns/PatternsTest.java), covering:

- **IdempotencyStore:** single execution + replay, payload hash mismatch rejection, concurrent in-flight conflict rejection, failure reservation cleanup, and TTL expiration.
- **CircuitBreaker:** threshold tripping, consecutive failure reset on success, `OPEN -> HALF_OPEN -> CLOSED` recovery, immediate reopen on probe failure, and bounded concurrent probes.
- **TokenBucketLimiter:** burst consumption, deterministic time-based refill, max-capacity clamping, and weighted permits.
- **FencedStorage:** stale lock holder rejection after a simulated pause, multiple sequential writes from the active lease holder, per-key token isolation, and invalid token rejection.

## Go Deeper

This repository covers the core patterns, failure-mode tables, and reference implementations. If you want deeper failure-mode drills, incident runbooks, and database/cache debugging guides from ProdRescue:

- **[Reliability and Failure Modes for System Design Interviews](https://store.prodrescueai.com/l/reliability-failure-modes?utm_source=github&utm_medium=readme&utm_campaign=distributed-systems-patterns):** Full failure-mode simulations, hands-on labs, and Staff-level interview drills covering timeouts, retries, load shedding, and partial failures.
- **[Production Engineering Operating System](https://store.prodrescueai.com/l/epxiu?utm_source=github&utm_medium=readme&utm_campaign=distributed-systems-patterns):** Complete production incident system covering triage, outage runbooks, failure labs, and backend reliability playbooks.
- **[PostgreSQL Production Debugging: Find Why Your API Times Out While the Database Is Online](https://store.prodrescueai.com/l/pwjrlt?utm_source=github&utm_medium=readme&utm_campaign=distributed-systems-patterns):** Diagnosing lock queues, connection pool starvation, and autovacuum stalls behind high-contention tables.
- **[SQL Performance Tuning Playbook: Fix Slow PostgreSQL and MySQL Queries When the Plan Changes](https://store.prodrescueai.com/l/dbglfz?utm_source=github&utm_medium=readme&utm_campaign=distributed-systems-patterns):** Fixing query plan regressions, index bloat, and latency spikes on relational workloads.
- **[Redis Production Debugging Field Guide: When Redis Looks Fine and the Database Is on Fire](https://store.prodrescueai.com/l/hrqvq?utm_source=github&utm_medium=readme&utm_campaign=distributed-systems-patterns):** Handling cache stampedes, hot keys, eviction cascades, and failover edge cases.

For on-call triage, see the [ProdRescue incident response playbooks](https://www.prodrescueai.com/incident-response-playbooks), or browse the full catalog on the [ProdRescue playbooks and resources page](https://www.prodrescueai.com/resources).

### Writing and Articles

- **Medium:** [medium.com/@devrimozcay](https://medium.com/@devrimozcay)
- **Substack:** [devrimozcay1.substack.com](https://devrimozcay1.substack.com/)

## Contributing

Bug fixes, edge-case additions, and new pattern proposals are welcome. See [CONTRIBUTING.md](CONTRIBUTING.md) before opening a pull request.

## License

MIT License. See [LICENSE](LICENSE).
