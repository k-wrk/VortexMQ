# ADR-004: Hybrid Reactive Scheduler (Event-Driven + Next-Wakeup Timer) & SQLite WAL Persistence

- **Status:** Accepted and Implemented
- **Context:** Designing the concurrent scheduling loop in Kotlin Coroutines and local transactional storage.

---

## 1. Context and Problem

A database-backed task scheduler faces a classic dilemma:
- **Fast polling (e.g., `SELECT` every `10ms`):** Continuously burns CPU and disk I/O even when the system is 100% idle.
- **Slow polling (e.g., `SELECT` every `2000ms`):** A task scheduled for immediate execution (`scheduleTime = now`) suffers up to 2 seconds of artificial dispatch latency.

---

## 2. Architectural Decision

### 2.1. Hybrid Reactive Wake-Up (`Channel.CONFLATED` + Exact Next-Event Calculation)

In [`TaskSchedulerEngine`](../src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt), we eliminated blind polling by combining **event-driven notification** with **calculated sleep**:

```kotlin
val sleepMs = runSingleCycle()
withTimeoutOrNull(sleepMs) {
    wakeUpChannel.receive()
}
```

At the end of every cycle (`runSingleCycle()`), the engine computes the earliest future instant (`earliestWakeUpAtMs`) across three sources:
1. **`nextTaskScheduleMs`**: The earliest future `schedule_time_ms` among all `SCHEDULED` tasks in `RUNNING` queues (queried via a SQLite B-Tree index).
2. **`now + waitForTokenMs`**: If due tasks are ready right now but [`TokenBucket`](../src/main/kotlin/com/vortexmq/engine/TokenBucket.kt) is empty, the bucket computes the exact millisecond delay until $1.0$ token is available.
3. **`now + cbPermission.waitMs`**: If [`QueueCircuitBreaker`](../src/main/kotlin/com/vortexmq/engine/QueueCircuitBreaker.kt) is `OPEN`, it reports the exact millisecond delay until the cooldown expires for a `HALF_OPEN` probe.

While the coordinator coroutine sleeps for `sleepMs`:
- If no external requests arrive, it wakes up **at the exact millisecond** the next task becomes due or the next token refills.
- If any API mutation occurs (new task ingested, `:run`, `:replay`, queue `:resume`, or an in-flight task finishes and frees a slot in `inFlightCount`), `notifyWakeUp()` sends a signal to `Channel<Unit>(Channel.CONFLATED)`, interrupting `withTimeoutOrNull` **immediately (< 1ms latency)**.

### 2.2. SQLite in WAL Mode (Write-Ahead Logging) + Transactional Locking

To keep v0.1 self-contained (single-node with zero external database containers), we chose **SQLite** with **JetBrains Exposed**, **HikariCP**, and **Flyway** ([`DatabaseFactory.kt`](../src/main/kotlin/com/vortexmq/infrastructure/persistence/DatabaseFactory.kt)):
- Enabled `PRAGMA journal_mode = WAL;` and `PRAGMA synchronous = NORMAL;` so concurrent reads never block writes.
- Added composite indexes tailored to the Scheduler's access patterns:
  - `idx_tasks_queue_state_schedule (queue_name, state, schedule_time_ms)`: Makes `claimNextDueTask` and `MIN(schedule_time_ms)` instant $O(\log N)$ operations.
  - `idx_tasks_state_lease (state, lease_expires_at_ms)`: Allows the *Lease Reaper* to detect expired leases without a full table scan.

---

## 3. Consequences

- **Positive:**
  - Immediate tasks dispatch in under `1ms` after `POST /tasks`.
  - Idle CPU consumption when no tasks are due is virtually zero.
- **Path to Multi-Node Clustering (v0.2+):**
  - Running multiple VortexMQ instances against a shared database only requires implementing [`TaskRepository`](../src/main/kotlin/com/vortexmq/port/TaskRepository.kt) on PostgreSQL using `SELECT ... FROM tasks WHERE ... FOR UPDATE SKIP LOCKED LIMIT 1` inside `claimNextDueTask`.
