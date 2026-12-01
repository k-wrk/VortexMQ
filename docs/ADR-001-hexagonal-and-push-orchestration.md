# ADR-001: Hexagonal Architecture (Ports & Adapters), Push vs. Pull Orchestration & Little's Law

- **Status:** Accepted and Implemented
- **Context:** Structural design of VortexMQ and the traffic-control model between queues and HTTP workers.

---

## 1. Context and Problem

Asynchronous messaging systems fall into two architectural families:
1. **Pull Model (e.g., Apache Kafka, AWS SQS, basic RabbitMQ):** The broker passively stores messages and *consumers* poll at their own pace. Concurrency control and retry logic end up scattered across each consumer's codebase.
2. **Orchestrated Push Model (e.g., GCP Cloud Tasks):** Microservices simply expose standard HTTP endpoints (webhooks/workers), while the **central orchestrator** takes responsibility for scheduling, controlling dispatch rate, limiting concurrent connections, managing timeouts, and executing retries with *exponential backoff*.

### The Risk of the Push Model
If a Push orchestrator fires HTTP requests as fast as producers enqueue tasks (for example, a burst of 2,000 tasks in 1 second), it causes an **internal denial-of-service (DDoS)** against the target worker, exhausting threads, database connections, or third-party API quotas.

---

## 2. Architectural Decision

### 2.1. Dual Flow Control Based on Little's Law ($L = \lambda \times W$)

In Queueing Theory, **Little's Law** states that the average number of concurrent requests in a system ($L$) equals the arrival rate ($\lambda$) multiplied by the average time each request takes to complete ($W$):

$$L = \lambda \times W$$

If we only control the rate $\lambda$ (`maxDispatchesPerSecond`), we remain vulnerable to latency degradation ($W$):
- **Normal Scenario:** $\lambda = 10\text{ req/s}$ and the worker responds in $W = 0.1\text{s}$ → we only have $L = 10 \times 0.1 = 1$ in-flight request at a time.
- **Degraded Scenario:** The worker's database slows down and $W$ rises to $8\text{s}$. Keeping $\lambda = 10\text{ req/s}$, the number of simultaneous open requests jumps to $L = 10 \times 8 = 80$, knocking the worker offline!

Therefore, we implemented **two orthogonal per-queue controls** in [`TaskSchedulerEngine`](../src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt):
1. **Throughput Control ($\lambda$) via Continuous [`TokenBucket`](../src/main/kotlin/com/vortexmq/engine/TokenBucket.kt) (Lazy Refill):**
   - Caps how many dispatches per second can start (`maxDispatchesPerSecond`), while absorbing short spikes up to bucket capacity (`maxBurstSize`).
   - Implemented with zero background threads: available tokens are computed mathematically on demand from `(nowMs - lastRefillTimeMs) * ratePerSecond`.
2. **Concurrency Control ($L$) via Atomic Semaphore (`inFlightCount` vs. `maxConcurrentDispatches`):**
   - Caps how many HTTP requests may be open simultaneously waiting for worker responses.
   - If `inFlightCount >= maxConcurrentDispatches`, the Dispatcher **stops claiming new tasks from that queue** until an in-flight request completes — creating **automatic backpressure** whenever $W$ increases.

### 2.2. Strict Hexagonal Architecture (Ports & Adapters)

To keep the concurrent engine and mathematical policies 100% deterministically testable (with a virtual clock and without spinning up an HTTP server or real database when unnecessary), we divided the system into 4 strict rings:

```mermaid
flowchart LR
    subgraph Inbound["Inbound Adapters (Ktor 3)"]
        REST["QueueRoutes / TaskRoutes"]
        UI["Control Plane Web UI"]
    end

    subgraph Core["Application Core"]
        Engine["Engine (Coroutines)\nTaskSchedulerEngine\nTokenBucket\nQueueCircuitBreaker"]
        Domain["Domain & Policies\nQueue / Task / TaskAttempt\nBackoffCalculator\nRetryPolicyEvaluator\nHmacSigner / TraceContext"]
        Ports["Outbound Ports\nQueueRepository\nTaskRepository\nTaskHttpTransport"]
    end

    subgraph Outbound["Outbound Adapters (Infra)"]
        SQLite["SqliteQueueRepository\nSqliteTaskRepository\n(Exposed + HikariCP WAL)"]
        Http["KtorHttpTaskExecutor\n(Ktor CIO Client)"]
    end

    REST --> Engine
    UI --> REST
    Engine --> Domain
    Engine --> Ports
    SQLite -.->|Implements| Ports
    Http -.->|Implements| Ports
```

---

## 3. Consequences

- **Positive:**
  - Domain policies ([`BackoffCalculator`](../src/main/kotlin/com/vortexmq/domain/policy/BackoffCalculator.kt), [`RetryPolicyEvaluator`](../src/main/kotlin/com/vortexmq/domain/policy/RetryPolicyEvaluator.kt), [`HmacSigner`](../src/main/kotlin/com/vortexmq/domain/policy/HmacSigner.kt)) are pure, side-effect-free functions testable in milliseconds.
  - Replacing SQLite with PostgreSQL in the future only requires implementing `PostgresTaskRepository` against [`TaskRepository`](../src/main/kotlin/com/vortexmq/port/TaskRepository.kt), without changing a single line of the scheduling engine or Ktor routes.
- **Trade-offs:**
  - Requires explicit mapping between domain models, Exposed tables, and REST API DTOs.
