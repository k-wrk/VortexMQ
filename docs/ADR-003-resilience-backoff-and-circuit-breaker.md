# ADR-003: Two-Layer Resilience — Exponential Backoff (`maxDoublings`), Circuit Breaker & DLQ

- **Status:** Accepted and Implemented
- **Context:** Handling isolated transient failures versus prolonged downstream service outages.

---

## 1. Context and Problem

When an HTTP worker returns an error (`500`, `503`, `429`, `4xx`) or times out, retrying immediately amplifies the failure (**Retry Storm**). Moreover, distributed systems experience two distinct failure modes:
1. **Isolated / Transient Task Failure:** A one-off database deadlock or dropped packet affecting a single task.
2. **Systemic Downstream Outage:** The entire target service is down or unreachable for several minutes.

If we rely solely on per-task retries during a systemic *Outage*, thousands of queued tasks will each attempt execution, fail consecutively, exhaust their `maxAttempts` budget, and flood the Dead Letter Queue (DLQ) unnecessarily.

---

## 2. Architectural Decision

We implemented a **three-tier resilience defense**:

### Tier 1: Two-Phase Exponential Backoff (`maxDoublings`) + Per-Task *Jitter*

Following the exact **GCP Cloud Tasks** specification in [`BackoffCalculator.kt`](../src/main/kotlin/com/vortexmq/domain/policy/BackoffCalculator.kt):
- For retry index $n \ge 0$ ($n = 0$ after the 1st failure):
  - **Phase 1 — Exponential ($n \le \text{maxDoublings}$):**
    $$\text{delay}(n) = \min\left(\text{maxBackoffMs},\; \text{minBackoffMs} \times 2^n\right)$$
  - **Phase 2 — Linear ($n > \text{maxDoublings}$):**
    Once $n$ exceeds `maxDoublings`, the delay stops doubling (preventing astronomical jumps) and grows linearly in steps of $\text{step} = \text{minBackoffMs} \times 2^{\text{maxDoublings}}$:
    $$\text{delay}(n) = \min\left(\text{maxBackoffMs},\; (n - \text{maxDoublings} + 1) \times \text{step}\right)$$
- **Jitter ($\pm 5\%$):** Desynchronizes waves of tasks that failed simultaneously, preventing *Thundering Herd* spikes.

### Tier 2: Automatic Per-Queue Circuit Breaker (`CLOSED` → `OPEN` → `HALF_OPEN`)

Implemented in [`QueueCircuitBreaker.kt`](../src/main/kotlin/com/vortexmq/engine/QueueCircuitBreaker.kt):

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN : consecutiveFailures >= failureThreshold
    OPEN --> HALF_OPEN : After openDurationMs\n(Pauses queue during OPEN without burning task retries!)
    HALF_OPEN --> CLOSED : Probe Task returns HTTP 2xx
    HALF_OPEN --> OPEN : Probe Task fails
```

- While the circuit is **`OPEN`**, `TaskSchedulerEngine` **does not claim new tasks from the queue**. Tasks remain `SCHEDULED` with their `attemptCount` untouched.
- Once `openDurationMs` elapses, the circuit transitions to **`HALF_OPEN`** and admits **exactly 1 probe task (`isProbe = true`)**. All other tasks wait for the probe's outcome:
  - If the probe returns `200..299`, the target service has recovered: the circuit closes (`CLOSED`) and normal queue dispatch resumes.
  - If the probe fails, the service is still unhealthy: the circuit reopens (`OPEN`) for another `openDurationMs`, protecting the rest of the backlog.

### Tier 3: Dead Letter Queue (DLQ) with Webhook & Replay

When an individual task exhausts `maxAttempts` or `maxRetryDurationMs`:
1. Its state transitions to `DEAD_LETTER` (preserving the original payload and full `task_attempts` history for root-cause analysis).
2. If `deadLetterConfig.webhookUrl` is configured on the queue, VortexMQ sends an asynchronous `POST` containing the complete failure report (`TASK_DEAD_LETTER`).
3. Once the underlying worker issue is fixed, operators can trigger **Redrive / Replay** for a single task (`POST /api/v1/queues/{q}/tasks/{t}:replay`) or the entire queue (`POST /api/v1/queues/{q}:replay-dlq`), resetting `attemptCount` for a fresh retry cycle while retaining `totalExecutionCount` for auditability.

---

## 3. Consequences

- **Positive:**
  - Brief glitches are absorbed by per-task Backoff; severe worker outages trip the Circuit Breaker and preserve the entire backlog without flooding the DLQ.
  - No message is ever silently discarded.
