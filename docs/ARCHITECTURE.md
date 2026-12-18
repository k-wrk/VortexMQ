# Architecture

VortexMQ is structured as a **Hexagonal (Ports & Adapters)** Kotlin + Ktor monolith compiled into a single lightweight container with embedded **SQLite WAL** persistence.

---

## High-Level System Architecture

![VortexMQ System Architecture](assets/diagrams/system-overview.svg)

| Layer | Package | Responsibilities |
| :--- | :--- | :--- |
| **Domain** | `com.vortexmq.domain.model` & `.policy` | Pure models (`Queue`, `Task`, `Schedule`), `RetryPolicyEvaluator`, `CronExpression`, `HmacSigner`, `TraceContext`. |
| **Ports** | `com.vortexmq.port` | Outbound repository interfaces (`QueueRepository`, `TaskRepository`, `ScheduleRepository`). |
| **Engine** | `com.vortexmq.engine` | Event-driven `TaskSchedulerEngine`, `TokenBucket`, `QueueCircuitBreaker`, `KtorHttpTaskExecutor`, `VortexEventHub` (SSE), `VortexMetricsRegistry`. |
| **Persistence** | `com.vortexmq.infrastructure.persistence` | SQLite WAL + HikariCP + Flyway migrations (`V1`, `V2`) + JetBrains Exposed repositories. |
| **Security** | `com.vortexmq.security` | `VortexApiKeyAuth` (Superadmin cookie + static & managed `vmq_live_*` API keys), `TargetUrlValidator` (SSRF guard). |
| **API & UI** | `com.vortexmq.api.routes`, `ui/` & `static/` | Ktor REST endpoints (`/api/v1/*`), OpenAPI 3 (`/openapi.json`, `/docs`), and the embedded Vue 3 + Vite Ruby/Bordeaux Control Plane (`ui/` built into `src/main/resources/static/`). See [Control Plane Guide](dashboard-guide.md). |

---

## Event-Driven Scheduler & Cron Loop

Instead of polling SQLite on a tight fixed timer, `TaskSchedulerEngine` uses a lock-free `Channel.CONFLATED` wake-up signal:

1. On every cycle, the engine runs **Lease Reaper** (recovering expired `DISPATCHING` leases), cleans up expired Tombstones, and evaluates **due Cron schedules** (enqueuing deterministic idempotent tasks `sched-<name>-<epochSec>`).
2. For each `RUNNING` queue, the engine checks in-flight concurrency (`L <= maxConcurrentDispatches`), **Circuit Breaker** permission, and **Token Bucket** availability before atomically claiming the highest-priority due task (`ORDER BY priority DESC, schedule_time_ms ASC`).
3. When no tasks are due immediately, the coordinator coroutine suspends until the earliest of: next scheduled task, next cron tick, token refill time, circuit cooldown, or an instant wake-up signal from an incoming HTTP request.

---

## Per-Queue Circuit Breaker

Each queue maintains an independent 3-state Circuit Breaker to protect struggling downstream workers from retry storms:

![Circuit Breaker State Machine](assets/diagrams/circuit-breaker-state-machine.svg)

- **CLOSED** — Normal HTTP push flow. Consecutive 5xx / timeout / connection failures increment the failure counter.
- **OPEN** — Triggered when `consecutiveFailures >= failureThreshold`. Tasks remain safely in `SCHEDULED` state without wasting attempts until `openDurationMs` elapses.
- **HALF_OPEN** — Allows a single probe task through. A `2xx` response immediately closes the circuit; a failure re-opens it.

---

## Asynchronous W3C Trace Context Propagation

Traditional synchronous tracing breaks across asynchronous queues because ingestion happens at `t = 0` while HTTP delivery may occur minutes later across multiple retries.

![W3C Trace Context Sequence](assets/diagrams/w3c-tracing-sequence.svg)

VortexMQ captures the producer's `traceparent` header (or generates a valid W3C `00-<traceId>-<spanId>-01`), persists it with the task, and generates a fresh child `spanId` for every HTTP push attempt while preserving the root 32-hex `traceId`.

---

## Zero-Trust HTTP Push Signing (HMAC-SHA256)

When a queue has `pushAuthConfig.hmacSecret` configured, every outbound HTTP push includes:

- `X-VortexMQ-Timestamp`: Unix epoch seconds
- `X-VortexMQ-Signature`: `v1=<hex(HMAC_SHA256(secret, "${timestamp}.${body}"))>`
- `X-VortexMQ-Queue-Name`, `X-VortexMQ-Task-Name`, `X-VortexMQ-Attempt-Count`, `X-VortexMQ-Trace-Id`

Workers verify the signature in constant time and reject stale timestamps to prevent replay attacks.
