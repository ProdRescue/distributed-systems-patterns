# 04. Retries, Backoff, and Circuit Breakers

Naive retries turn minor downstream hiccups into full fleet outages. When a dependency slows down from 20 ms to 2,000 ms, every caller that retries 3 times multiplies incoming traffic by 4x at the exact moment the dependency has the least capacity to absorb it. Across a 3-hop service chain, 3 retries per hop produces up to 64x amplification at the leaf database.

## When to Use

Apply bounded retries with jitter, retry budgets, circuit breakers, and bulkheads at every synchronous network boundary (HTTP/gRPC clients, database pools, cache clients, third-party payment or messaging gateways).

Never retry non-idempotent operations unless the server supports idempotency keys (see [Pattern 01](01-idempotency-and-deduplication.md)). Never retry deterministic 4xx errors such as `400 Bad Request`, `401 Unauthorized`, or `422 Unprocessable Entity`.

## Circuit Breaker State Machine

A circuit breaker stops callers from hammering an unhealthy dependency, giving it room to recover while failing fast so caller thread pools do not saturate.

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN: Consecutive failures >= threshold
    OPEN --> HALF_OPEN: Cooldown window elapsed
    HALF_OPEN --> CLOSED: Consecutive probe successes >= threshold
    HALF_OPEN --> OPEN: Any probe fails
```

### Key Design Mechanics

1. **Full Jitter on Exponential Backoff:** Instead of sleeping `min(cap, base * 2^attempt)` (which synchronizes all clients into retry waves), sleep a uniform random duration in `[0, min(cap, base * 2^attempt)]`.
2. **Retry Budgets:** Cap total retries across a client instance to a fixed share of total requests (commonly 10% of requests over a rolling 10-second window). If error rates spike across the entire service, retries automatically throttle instead of amplifying load.
3. **Bulkhead Isolation:** Separate thread pools, connection pools, or semaphores per downstream dependency. A slow recommendation engine must never starve the thread pool serving checkout requests.
4. **Load Shedding:** When a service's own queue depth or latency exceeds its SLO budget, reject new low-priority requests immediately with `503 Service Unavailable` (plus `Retry-After`) rather than letting every request time out after 30 seconds.

## Failure Modes

| Failure Mode | Production Symptom | Root Cause | Mitigation |
| :--- | :--- | :--- | :--- |
| Retry storm (cascading overload) | Downstream CPU pegged at 100% long after original fault cleared | Retries configured at multiple layers (SDK + Envoy + API gateway) without budgets | Retry at only one layer (typically the leaf client or gateway), enforce a 10% retry budget, use full jitter |
| Timeout inversion | Caller times out at 2 s while downstream keeps working for 30 s | Downstream timeout larger than caller timeout; no deadline propagation | Propagate remaining request deadline (gRPC deadline or HTTP header) and abort work once expired |
| Thundering herd in `HALF_OPEN` | Dependency crashes again the millisecond the circuit opens for probing | Unlimited concurrent callers enter `HALF_OPEN` simultaneously | Cap concurrent `HALF_OPEN` probes strictly (for example, 1 to 3 in-flight probes) |
| Shared pool starvation | Entire API returns 503 even though only one third-party webhook is slow | All outbound HTTP calls share a single connection pool or executor | Isolate dependencies into separate bulkheads (dedicated pools or per-dependency semaphores) |
| False tripping on client errors | Circuit opens during a bad client deploy sending invalid payloads | Breaker counts `400` / `404` responses as dependency failures | Count only network errors, timeouts, and `5xx` / `429` responses toward breaker failure thresholds |

## Subtle Edge Cases

1. **Per-instance vs. global circuit state.** An in-process circuit breaker only sees its own pod's traffic. In a 200-pod fleet with low RPS per pod, a failure threshold of 20 consecutive errors may take minutes to trip, or pods may oscillate out of sync. Use sliding time windows or percentage-based error thresholds with a minimum request volume (for example, >= 20 requests in 10 seconds and >= 50% failure rate).
2. **Fallbacks must be tested under failure.** A fallback that queries another overloaded database or triggers a cache miss storm makes an incident worse. Prefer cached stale data, degraded partial responses, or clean fast-fail errors.
3. **Timeouts are mandatory.** A circuit breaker without a tight socket/read timeout is useless: threads block forever on hung TCP sockets and never record a failure.

## Trade-offs

- **Aggressive breaker thresholds** protect the caller quickly but risk unnecessary fast-fails during brief blips or rolling restarts.
- **Conservative thresholds** avoid false positives but allow more caller threads to pile up during a genuine outage.

## Runnable Java 21 Implementation

See [`CircuitBreaker.java`](../code/src/main/java/dev/prodrescue/patterns/CircuitBreaker.java) and its tests in [`PatternsTest.java`](../code/src/test/java/dev/prodrescue/patterns/PatternsTest.java). It implements the `CLOSED -> OPEN -> HALF_OPEN -> CLOSED` state machine with deterministic clock injection, cooldown enforcement, immediate reopen on probe failure, and bounded concurrent `HALF_OPEN` probes.

For full system design failure-mode drills and interview follow-up questions on timeouts, retries, and load shedding, see [Reliability and Failure Modes for System Design Interviews](https://devrimozcay.gumroad.com/l/reliability-failure-modes?utm_source=github&utm_medium=readme&utm_campaign=distributed-systems-patterns).
