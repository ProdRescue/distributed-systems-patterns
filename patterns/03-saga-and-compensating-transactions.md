# 03. Sagas and Compensating Transactions

Distributed two-phase commit (2PC / XA) locks resources across services while waiting for a coordinator, which destroys availability and throughput under network partitions. The Saga pattern replaces a single distributed ACID transaction with a sequence of local transactions, where each step has a compensating action that semantically undoes its effect if a later step fails.

## When to Use

Use a Saga when a business workflow spans multiple services or databases (for example, order placement touching Inventory, Payments, and Shipping) and must reach a consistent final state without holding cross-service locks.

Skip Sagas if all tables live in the same database. A single local ACID transaction is simpler, faster, and strictly isolated.

## Orchestration vs. Choreography

- **Choreography:** Services emit events and react to each other without a central coordinator. Works for 2 to 3 steps; turns into an unreadable web of cyclic dependencies and invisible failure states beyond 4 steps.
- **Orchestration:** A dedicated Saga orchestrator (or workflow engine such as Temporal) drives the state machine, tracks step outcomes, and triggers compensations in reverse order. Preferred for financial, checkout, and fulfillment flows.

```mermaid
stateDiagram-v2
    [*] --> ReserveInventory
    ReserveInventory --> AuthorizePayment: Reserved
    ReserveInventory --> Failed: Out of stock

    AuthorizePayment --> CreateShipment: Authorized (Pivot)
    AuthorizePayment --> ReleaseInventory: Declined

    CreateShipment --> Completed: Label created
    CreateShipment --> RetryShipment: Transient error
    RetryShipment --> CreateShipment: Backoff

    ReleaseInventory --> Failed: Compensated
    Completed --> [*]
    Failed --> [*]
```

## Pivot, Compensatable, and Retriable Transactions

Every Saga splits into three step classes around a **pivot transaction**:

1. **Compensatable steps (before the pivot):** Can be undone if a later step fails (for example, `ReserveInventory`, `PlaceAuthHold`).
2. **Pivot transaction:** The point of no return (for example, `CapturePayment` or `ShipPackage`). If the pivot fails, run backward recovery on earlier steps. If the pivot succeeds, the Saga must complete via forward recovery.
3. **Retriable steps (after the pivot):** Guaranteed to eventually succeed when retried with idempotency (for example, `SendReceiptEmail`, `UpdateLoyaltyPoints`). Never compensate backward past a committed pivot without a separate business refund workflow.

## Failure Modes

| Failure Mode | Production Symptom | Root Cause | Mitigation |
| :--- | :--- | :--- | :--- |
| Dirty reads (lack of isolation) | Customer sees order as confirmed, then it disappears 3 seconds later | Sagas provide ACD without Isolation; intermediate states are visible to other queries | Use **semantic locks**: mark records `PENDING_CONFIRMATION` until the Saga finishes |
| Non-idempotent compensation | Inventory count inflated above actual stock after retry | Compensating action (`+1 stock`) ran twice due to network timeout | Store `saga_id` and `step_name` in a deduplication table on every participant |
| Compensation arrives before action | `ReleaseInventory` runs before `ReserveInventory` is processed | Asynchronous out-of-order message delivery | Record a tombstone (`CANCELLED`) for that `saga_id` so the late `ReserveInventory` becomes a no-op |
| Lost orchestrator state | Orders stuck forever in `PROCESSING` after deploy | Orchestrator kept workflow state only in memory | Persist every state transition to durable storage before issuing the next command |
| Unbounded compensation failure | Stuck Saga blocks customer funds indefinitely | Downstream refund API returns 500 for 6 hours | Retry compensations with exponential backoff + jitter; route to an operator dead-letter queue with reconciliation tooling |

## Subtle Edge Cases

1. **Commutative updates vs. semantic locks.** If two Sagas concurrently reserve inventory on the same SKU, semantic locks (an explicit `reservations` table with `status = PENDING`) prevent overselling without blocking unrelated reads.
2. **Backward recovery cannot erase external side effects.** You cannot un-send an email or un-charge a settled bank wire. Compensation is a **new forward business event** (a refund transaction, a cancellation notice), never a SQL `ROLLBACK`.
3. **Reconciliation as the final safety net.** Even well-built Sagas suffer from bugs and third-party API drift. Run a periodic reconciliation job that compares local order state against payment provider settlement reports and alerts on discrepancies.

## Trade-offs

| Dimension | Choreography | Orchestration |
| :--- | :--- | :--- |
| Coupling | Services coupled to event schemas | Orchestrator coupled to participant APIs |
| Visibility into stuck flows | Hard (requires distributed tracing) | High (single state table per `saga_id`) |
| Risk of cyclic dependencies | High as steps grow | Low (explicit DAG / state machine) |
| Operational overhead | Low for 2 to 3 steps | Requires persistent state store or workflow engine |
