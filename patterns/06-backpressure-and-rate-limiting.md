# 06. Backpressure and Rate Limiting

When arrival rate exceeds service capacity, an unbounded queue does not absorb load; it turns a brief traffic spike into minutes of latency death. By Little's Law (`L = lambda * W`), if a service can process 100 requests/second and 1,000 requests sit in a queue, every incoming request waits 10 seconds before execution even starts. By the time it runs, the client has already timed out and retried, filling the queue with dead work.

## When to Use

Apply rate limiting at external ingress boundaries (per tenant, per API key, per IP) to enforce fairness and protect shared infrastructure. Apply bounded queues and adaptive concurrency limits internally at every service hop so overload causes fast rejection instead of memory exhaustion and cascading timeouts.

## Flow: Admission Control, Bounded Queue, and Load Shedding

```mermaid
flowchart LR
    Req[Incoming Traffic] --> RL{Token Bucket<br/>Rate Limiter}
    RL -->|No token| R429[429 Too Many Requests<br/>Retry-After]
    RL -->|Allowed| Conc{Adaptive Concurrency<br/>& Bounded Queue}
    Conc -->|Queue full| R503[503 Service Unavailable<br/>Fast Load Shed]
    Conc -->|Admitted| Workers[Worker Pool]
    Workers --> DB[(Downstream DB)]
```

## Core Mechanisms

### 1. Token Bucket Rate Limiter
A bucket holds up to `maxCapacity` tokens and refills at a steady `refillTokensPerSecond` rate. Each request consumes 1 (or `k` weighted) tokens.
- **Strength:** Allows controlled short bursts up to `maxCapacity` while enforcing a strict long-term average rate. Constant `O(1)` memory per key.
- **Weakness:** In distributed deployments across many API nodes, local buckets allow `N * rate` unless coordinated via Redis (atomic Lua script) or sticky routing.

### 2. Sliding Window Counter
Combines the current fixed window count with a weighted fraction of the previous window count. Smooths out the 2x boundary-burst problem of naive fixed windows while keeping `O(1)` storage per key.

### 3. Bounded Queues + LIFO or Deadline Checking
Always put an explicit upper bound on executor queues and channel buffers. When a queue is near full, check the request's remaining deadline before starting work. Under severe overload, LIFO (serving the freshest requests first while shedding stale ones) often recovers goodput faster than FIFO, where every single request times out right before reaching the front of the queue.

### 4. Adaptive Concurrency Limits
Static rate limits break when downstream latency changes (for example, a database failover cuts throughput in half). Adaptive limiters (such as AIMD or Vegas-style controllers) dynamically shrink the maximum in-flight concurrency when p99 latency rises above baseline, and slowly increase it when latency stays healthy.

## Failure Modes

| Failure Mode | Production Symptom | Root Cause | Mitigation |
| :--- | :--- | :--- | :--- |
| Unbounded queue OOM | Heap climbs steadily, GC pauses spike, pod killed by OOMKiller | Using `Executors.newFixedThreadPool()` (unbounded `LinkedBlockingQueue`) | Use an explicit bounded `ArrayBlockingQueue` with a fast-fail rejection handler returning `503` |
| Fixed-window boundary burst | 2x allowed traffic hits database at `:59` and `:00` second mark | Naive `INCR key:{minute}` counter resets at minute boundary | Use Token Bucket or Sliding Window Counter |
| Rate limiter becomes single point of failure | Entire API goes down when Redis latency spikes | Synchronous blocking call to central Redis on every request with no fail-open or local fallback | Use local token buckets synced periodically or fail-open with conservative local caps when Redis is unreachable |
| Goodput collapse under FIFO queue | 100% of requests time out even though service is processing at max CPU | Workers spend 100% of CPU executing requests whose callers already disconnected | Enforce small bounded queues, propagate deadlines, and drop expired requests before execution |
| Noisy neighbor starvation | One tenant's batch script slows checkout for all other tenants | Global rate limit only, with no per-tenant quota | Combine per-tenant token buckets with a global service concurrency cap |

## Subtle Edge Cases

1. **Weighted endpoints.** A `GET /health` call and a `POST /reports/export` call do not cost the same CPU or DB IOPS. Assign token weights (for example, 1 token for simple reads, 10 tokens for heavy exports) so one expensive endpoint cannot exhaust a tenant's shared backend capacity.
2. **Rejecting requests must be cheap.** If generating a `429` or `503` response logs a full stack trace, queries the database for user metadata, and allocates large JSON error objects, your service can still fall over just rejecting traffic. Keep rejection paths allocation-light and log sampled metrics instead of per-request stack traces.
3. **Always return `Retry-After`.** Without a `Retry-After` header (ideally with jitter), well-behaved clients immediately retry and keep your ingress saturated.

## Trade-offs

| Algorithm | Memory per Key | Burst Handling | Boundary Accuracy |
| :--- | :--- | :--- | :--- |
| Token Bucket | `O(1)` (2 numbers) | Configurable burst up to capacity | Smooth continuous refill |
| Leaky Bucket | `O(1)` (queue / water level) | Smooths output to constant rate | Strict pacing, drops bursts |
| Sliding Window Log | `O(N)` timestamps | Exact | Exact, high memory at scale |
| Sliding Window Counter | `O(1)` (2 counters) | Good approximation | Eliminates 2x fixed-window spike |

## Runnable Java 21 Implementation

See [`TokenBucketLimiter.java`](../code/src/main/java/dev/prodrescue/patterns/TokenBucketLimiter.java) and its tests in [`PatternsTest.java`](../code/src/test/java/dev/prodrescue/patterns/PatternsTest.java). It implements a deterministic, clock-injected Token Bucket supporting burst capacity, continuous nanosecond refill, capacity clamping, and weighted permits.
