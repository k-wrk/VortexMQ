# ADR-002: Delivery Guarantees (At-Least-Once), Tombstone Pattern & Lease Reaper

- **Status:** Accepted and Implemented
- **Context:** Preventing message loss and duplicate creation across network failures or orchestrator process crashes.

---

## 1. Context and the Two Generals' Problem

In any distributed system communicating over an unreliable network (such as HTTP over TCP/IP), it is mathematically impossible to guarantee pure **Exactly-Once** delivery without a shared two-phase commit (2PC) protocol between orchestrator and worker.

Consider this real-world failure scenario:
1. VortexMQ sends `POST /payments` to the worker.
2. The worker charges the customer's card, commits to its database, and sends `HTTP 200 OK`.
3. The TCP connection drops 1 millisecond before the `200 OK` packet reaches VortexMQ (or the VortexMQ process loses power).

From VortexMQ's perspective, the call timed out. It has two options:
- **Do not retry (*At-Most-Once*):** Risk silently losing the task if the failure happened *before* the worker processed it.
- **Retry (*At-Least-Once*):** Guarantee no task is ever lost, accepting that the worker may receive the same task more than once.

---

## 2. Architectural Decision

Following **GCP Cloud Tasks**, we adopt **At-Least-Once Delivery** reinforced by three complementary mechanisms:

### 2.1. Ingestion Deduplication via the *Tombstone* Pattern

When a producer experiences a network glitch while calling `POST /api/v1/queues/{queue}/tasks`, it will often retry the task-creation request.
If the first request already created the task — and worse, if that task already ran in `20ms` and completed or was canceled — how do we prevent the retry from creating a duplicate task?

**Solution ([`TaskTombstonesTable`](../src/main/kotlin/com/vortexmq/infrastructure/persistence/Tables.kt#L94-L105)):**
- When the producer supplies a deterministic `name` (e.g., `"order-9021-capture"`), [`SqliteTaskRepository.createWithTombstone`](../src/main/kotlin/com/vortexmq/infrastructure/persistence/SqliteTaskRepository.kt#L38-L120) checks `task_tombstones` inside the same `SERIALIZABLE` transaction.
- If a *tombstone* exists for `(queue_name, task_name)` with `expires_at_ms > now`, the API immediately rejects creation with **`HTTP 409 Conflict` (`TASK_ALREADY_EXISTS_TOMBSTONE`)**.
- Even after the task completes (`SUCCEEDED`) or is canceled (`CANCELED` / `Purge`), its tombstone remains active until the queue's `tombstoneTtlMs` expires (default: 1 hour).

### 2.2. Dispatch Fault Tolerance: *Lease (Visibility Timeout)* + *Lease Reaper*

If VortexMQ simply fetched `SCHEDULED` tasks and tracked execution state only in RAM during the HTTP call, a server crash would lose track of in-flight work.
Conversely, if it transitioned the database row to `DISPATCHING` and the process suffered a `kill -9` mid-request, the task would remain stuck in `state = 'DISPATCHING'` in SQLite forever (*zombie task*).

**Solution ([`claimNextDueTask`](../src/main/kotlin/com/vortexmq/infrastructure/persistence/SqliteTaskRepository.kt#L152-L202) & [`recoverExpiredLeases`](../src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt#L384-L466)):**
1. When claiming a task (`SCHEDULED` → `DISPATCHING`), the Dispatcher persists a **lease deadline (`lease_expires_at_ms`)**:
   $$\text{leaseExpiresAt} = \text{now} + \text{dispatchDeadlineMs} + 5000\text{ms}$$
2. On every engine cycle, the **Lease Reaper** queries tasks matching:
   ```sql
   SELECT * FROM tasks WHERE state = 'DISPATCHING' AND lease_expires_at_ms <= :nowMs
   ```
3. Any task matched here had its execution interrupted by a catastrophic failure. The Reaper records a [`TaskAttempt`](../src/main/kotlin/com/vortexmq/domain/model/TaskModels.kt#L81-L97) with `outcome = LEASE_EXPIRED` and passes the task to [`RetryPolicyEvaluator`](../src/main/kotlin/com/vortexmq/domain/policy/RetryPolicyEvaluator.kt), rescheduling it with *Exponential Backoff* or moving it to the *DLQ*.

### 2.3. Idempotency Headers on Outbound Push

To enable target workers to implement receiver-side idempotency, every HTTP dispatch injects:
- `X-VortexMQ-TaskId`: Globally unique key (`{queueName}:{taskName}`).
- `X-VortexMQ-TaskName`: Business identifier of the task.
- `X-VortexMQ-TaskRetryCount`: `0` on the first delivery, `1` on the first retry, and so on.
- `X-VortexMQ-TaskExecutionCount`: Cumulative execution count (including DLQ *replays*).

---

## 3. Consequences

- **Positive:**
  - Zero orphaned tasks even after abrupt JVM or container crashes.
  - Producers can safely retry task creation using deterministic names without risking duplicate side effects.
- **Trade-offs:**
  - Requires temporary storage in `task_tombstones` (periodically pruned by `cleanupExpiredTombstones`).
