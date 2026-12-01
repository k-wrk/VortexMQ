# VortexMQ — Architecture Guide & Architectural Decision Records (ADRs)

This directory documents in depth the architecture and engineering decisions behind **VortexMQ** (an HTTP Push Task Queue inspired by **Google Cloud Tasks**, built with **Kotlin / Ktor / Coroutines / Flyway / SQLite WAL**).

This documentation serves both as the technical specification for operating VortexMQ in production and as a practical reference on **Software Architecture**, **Asynchronous Concurrency**, and **Distributed Systems**.

---

## Index of Architectural Decision Records (ADRs)

1. [**ADR-001: Hexagonal Architecture (Ports & Adapters), Push vs. Pull Orchestration & Little's Law**](./ADR-001-hexagonal-and-push-orchestration.md)
   - Why *Push* queues invert the responsibility for flow control.
   - Practical application of **Little's Law** ($L = \lambda \times W$) combining a **Token Bucket** ($\lambda$) and a **Concurrency Semaphore** ($L$).
   - Strict separation of concerns into pure Hexagonal layers in Kotlin.
2. [**ADR-002: Delivery Guarantees (At-Least-Once), Tombstone Pattern & Lease Reaper**](./ADR-002-at-least-once-tombstones-and-leases.md)
   - Why pure *Exactly-Once* is impossible over arbitrary HTTP calls (Two Generals' Problem).
   - How to achieve **End-to-End Idempotency**: *Tombstones* at ingestion (`HTTP 409 Conflict`) + deterministic headers (`X-VortexMQ-TaskId`, `X-VortexMQ-TaskRetryCount`) on dispatch.
   - Recovering from catastrophic process crashes (`kill -9`) mid-HTTP request using **Visibility Timeout / Lease Reaper**.
3. [**ADR-003: Two-Layer Resilience — Exponential Backoff (`maxDoublings`), Circuit Breaker & DLQ**](./ADR-003-resilience-backoff-and-circuit-breaker.md)
   - The mathematics of GCP Cloud Tasks' **Two-Phase Backoff** (Exponential phase up to `maxDoublings`, followed by a Linear phase up to `maxBackoff`) and the role of *Jitter* against *Thundering Herds*.
   - Why per-task backoff alone is insufficient during a full downstream outage, and how the **Per-Queue Circuit Breaker** (`CLOSED` → `OPEN` → `HALF_OPEN` with a single probe task) protects the remaining backlog.
   - **Dead Letter Queue (DLQ)** strategy with inspection retention, failure webhooks, and *Replay* (`:replay` / `:replay-dlq`).
4. [**ADR-004: Hybrid Reactive Scheduler (Event-Driven + Next-Wakeup Timer) & SQLite WAL Persistence**](./ADR-004-reactive-scheduler-and-sqlite-wal.md)
   - Why fixed-interval database polling introduces latency and wastes CPU/I/O.
   - Combining `Channel.CONFLATED` + `withTimeoutOrNull(nextWakeUpMs)` in Kotlin Coroutines for **sub-millisecond dispatch latency** with **zero idle CPU**.
   - Concurrency modeling and composite indexes in SQLite `WAL` (*Write-Ahead Logging*).
5. [**ADR-005: Zero-Trust Security (`HMAC-SHA256`) & Distributed Observability (`W3C traceparent`, Prometheus & SSE)**](./ADR-005-zero-trust-hmac-and-distributed-tracing.md)
   - Cryptographic signing of Push payloads (`X-VortexMQ-Signature: t=...,v1=...`) with constant-time comparison and an anti-replay window.
   - Propagating **Distributed Tracing (W3C `traceparent`)** context across asynchronous temporal boundaries (generating *Child Spans* per attempt).
   - Telemetry via Prometheus (`/metrics`) and reactive streaming via **Server-Sent Events (SSE)**.
6. [**ADR-006: Cooperative Backpressure (`Retry-After`), Priority Scheduling & Graceful In-Flight Draining**](./ADR-006-cooperative-backpressure-priority-and-graceful-drain.md)
   - Honoring the standard HTTP `Retry-After` header on `429`/`503` responses and optional *Fail-Fast* via `nonRetryableStatusCodes`.
   - Preventing *Head-of-Line Blocking* by ordering due tasks by `priority DESC, schedule_time_ms ASC`.
   - Graceful shutdown (`stop(drainTimeoutMs)`) waiting for in-flight HTTP requests to complete before closing the database.

---

## Complete System Overview

```mermaid
flowchart TB
    subgraph Producer["1. Ingestion (Producer)"]
        Client["HTTP Client / Microservice"]
    end

    subgraph KtorAPI["2. Transport & Security Layer (Ktor 3 REST & SSE)"]
        IngestRoute["POST /api/v1/queues/:q/tasks\n(API Key Auth, SSRF Check, W3C traceparent)"]
        ControlRoute["Queue & DLQ Controls\n(:pause, :resume, :purge, :replay)"]
        ObsRoute["Observability\n(GET /metrics & SSE /events/stream)"]
    end

    subgraph Persistence["3. Transactional Persistence (SQLite WAL + Exposed + Flyway)"]
        Tombstones[("task_tombstones\n(HTTP 409 Barrier)")]
        TasksDB[("tasks\n(State + Lease + Schedule)")]
        AttemptsDB[("task_attempts\n(Immutable Audit Log)")]
    end

    subgraph Engine["4. Concurrent Engine (TaskSchedulerEngine - Coroutines)"]
        WakeChannel["Wake-Up Signal\n(Channel.CONFLATED)"]
        Reaper["Lease Reaper\n(Recovers Expired DISPATCHING)"]
        CB["QueueCircuitBreaker\n(CLOSED / OPEN / HALF_OPEN)"]
        TB["Continuous TokenBucket\n(Rate λ: maxDispatchesPerSecond)"]
        Sem["Atomic inFlight Semaphore\n(Concurrency L: maxConcurrentDispatches)"]
        Backoff["RetryPolicyEvaluator &\nBackoffCalculator (maxDoublings)"]
    end

    subgraph Outbound["5. HTTP Push Dispatch (KtorHttpTaskExecutor)"]
        Signer["HmacSigner (HMAC-SHA256) +\nW3C Child Span Propagator"]
        Target["Target HTTP Worker"]
        DLQHook["DLQ Webhook"]
    end

    Client -->|POST + API Key + traceparent| IngestRoute
    IngestRoute -->|1. Verify/Reserve ID| Tombstones
    IngestRoute -->|2. Persist SCHEDULED| TasksDB
    IngestRoute -->|3. Wake in <1ms| WakeChannel

    WakeChannel --> Reaper
    Reaper --> TasksDB
    WakeChannel --> CB
    CB -->|Permit OK or Probe| TB
    TB -->|Token OK| Sem
    Sem -->|Claim + Lease| TasksDB
    Sem --> Signer
    Signer -->|Signed HTTP Push| Target
    Target -->|Status 2xx / 4xx / 5xx / Timeout| Backoff
    Backoff -->|Record Attempt| AttemptsDB
    Backoff -->|Update State / Next ETA| TasksDB
    Backoff -->|Record Success/Failure| CB
    Backoff -->|If retries exhausted| DLQHook
    Backoff -->|Emit SSE Event + Metrics| ObsRoute
```
