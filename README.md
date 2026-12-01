# VortexMQ

[![CI](https://github.com/k-wrk/VortexMQ/actions/workflows/ci.yml/badge.svg)](https://github.com/k-wrk/VortexMQ/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/k-wrk/VortexMQ?display_name=tag)](https://github.com/k-wrk/VortexMQ/releases)
[![License: Apache 2.0](https://img.shields.io/badge/License-Apache_2.0-22c55e.svg)](LICENSE)
[![Docker GHCR](https://img.shields.io/badge/ghcr.io-k--wrk%2Fvortexmq-2496ED?logo=docker&logoColor=white)](https://github.com/k-wrk/VortexMQ/pkgs/container/vortexmq)

**VortexMQ** is a self-hosted, production-ready, open-source **HTTP Push Task Queue** inspired by **Google Cloud Tasks**. Built with **Kotlin 2.1**, **Ktor 3**, **JDK 21**, **Coroutines**, **Flyway**, and **SQLite (JetBrains Exposed + HikariCP in WAL mode)**, VortexMQ delivers reliable, rate-limited, cryptographically signed HTTP task orchestration in a single lightweight binary or container.

> **v0.1.0 Release:** Production-hardened single-node deployment with fail-fast API key authentication, SSRF target protection, secret masking, Flyway schema migrations, Kubernetes-ready health probes, and an embedded 6-screen Control Plane UI.

---

## Quickstart with Docker

### Production Mode (Fail-Fast Auth & SSRF Protection Enabled)

```bash
docker run -d --name vortexmq \
  -p 8080:8080 \
  -v vortexmq-data:/data \
  -e VORTEXMQ_MODE=production \
  -e VORTEXMQ_API_KEYS="replace-with-strong-random-key" \
  -e VORTEXMQ_DB_URL="jdbc:sqlite:/data/vortexmq.db" \
  ghcr.io/k-wrk/vortexmq:0.1.0
```

### Local Demo / Chaos Lab Mode (No Auth, Sample Queues & Mock Worker)

```bash
docker run --rm -p 8080:8080 \
  -e VORTEXMQ_MODE=dev \
  ghcr.io/k-wrk/vortexmq:0.1.0
```

Then open the embedded Control Plane at `http://localhost:8080/`.

---

## Quick API Key Authentication Example

In production mode, all `/api/v1/*` management and ingestion routes require an API key via either `Authorization: Bearer <key>` or `X-API-Key: <key>` (validated in constant time):

```bash
# 1. Create a rate-limited queue with HMAC signing and circuit breaker
curl -X POST http://localhost:8080/api/v1/queues \
  -H "Authorization: Bearer replace-with-strong-random-key" \
  -H "Content-Type: application/json" \
  -d '{
    "name": "payments-push",
    "rateLimits": { "maxDispatchesPerSecond": 20.0, "maxBurstSize": 10, "maxConcurrentDispatches": 5 },
    "retryConfig": { "maxAttempts": 5, "minBackoffMs": 1000, "maxBackoffMs": 60000, "maxDoublings": 3 },
    "pushAuthConfig": { "hmacSecret": "whsec_live_your_signing_secret" }
  }'

# 2. Enqueue a task (also works with -H "X-API-Key: replace-with-strong-random-key")
curl -X POST http://localhost:8080/api/v1/queues/payments-push/tasks \
  -H "X-API-Key: replace-with-strong-random-key" \
  -H "Content-Type: application/json" \
  -d '{
    "name": "order-9021-capture",
    "priority": 20,
    "httpRequest": {
      "method": "POST",
      "url": "https://api.example.com/webhooks/payments",
      "body": "{\"orderId\": 9021, \"amount\": 249.90}"
    }
  }'
```

---

## Core Architectural Pillars

1. **Hexagonal Architecture (Ports & Adapters):**
   - **Pure Domain (`com.vortexmq.domain`)**: State models (`Queue`, `Task`, `TaskAttempt`) and mathematical policies ([`BackoffCalculator`](src/main/kotlin/com/vortexmq/domain/policy/BackoffCalculator.kt), [`RetryPolicyEvaluator`](src/main/kotlin/com/vortexmq/domain/policy/RetryPolicyEvaluator.kt), [`HmacSigner`](src/main/kotlin/com/vortexmq/domain/policy/HmacSigner.kt), [`TraceContext`](src/main/kotlin/com/vortexmq/domain/policy/TraceContext.kt)) completely decoupled from frameworks, databases, and network I/O.
   - **Outbound Ports (`com.vortexmq.port`)**: Transactional contracts [`QueueRepository`](src/main/kotlin/com/vortexmq/port/QueueRepository.kt) and [`TaskRepository`](src/main/kotlin/com/vortexmq/port/TaskRepository.kt).
   - **Concurrent Execution Engine (`com.vortexmq.engine`)**: [`TokenBucket`](src/main/kotlin/com/vortexmq/engine/TokenBucket.kt), [`QueueCircuitBreaker`](src/main/kotlin/com/vortexmq/engine/QueueCircuitBreaker.kt), [`TaskSchedulerEngine`](src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt), [`VortexMetricsRegistry`](src/main/kotlin/com/vortexmq/engine/VortexMetricsAndEvents.kt), and [`KtorHttpTaskExecutor`](src/main/kotlin/com/vortexmq/engine/HttpTaskExecutor.kt).
   - **Infrastructure, Security & Transport (`com.vortexmq.infrastructure`, `com.vortexmq.security`, `com.vortexmq.api`)**: Flyway-versioned SQLite WAL tables via JetBrains Exposed + HikariCP, constant-time API key authentication, SSRF target URL validation, Ktor 3 REST endpoints, SSE streaming, and the embedded Web Control Plane.

2. **Dual Flow Control via Little's Law ($L = \lambda \times W$):**
   - **Dispatch Rate ($\lambda$ — `maxDispatchesPerSecond`)**: Continuous **Token Bucket (Lazy Evaluation)** in [`TokenBucket.kt`](src/main/kotlin/com/vortexmq/engine/TokenBucket.kt).
   - **In-Flight Concurrency ($L$ — `maxConcurrentDispatches`)**: Per-queue atomic semaphore (`inFlightCount`) providing automatic backpressure when worker latency rises.

3. **Three-Layer Resilience (2-Phase Backoff, Circuit Breaker & DLQ):**
   - **2-Phase Exponential/Linear Backoff (`maxDoublings`)** with jitter plus cooperative `Retry-After` honoring and optional fail-fast `nonRetryableStatusCodes`.
   - **Automatic Per-Queue Circuit Breaker (`CLOSED` → `OPEN` → `HALF_OPEN`)** in [`QueueCircuitBreaker.kt`](src/main/kotlin/com/vortexmq/engine/QueueCircuitBreaker.kt) with single-task probe recovery.
   - **Dead Letter Queue (DLQ)** with async webhook notification and single (`:replay`) or batch (`:replay-dlq`) redrive.

4. **Zero-Trust Security & Production Hardening:**
   - **Inbound Auth & SSRF Defense:** Constant-time API key auth (`Authorization: Bearer` / `X-API-Key`), DNS-resolving SSRF protection blocking private/loopback/link-local/metadata IPs, and automatic API secret masking (`***`).
   - **Outbound Push Signing (`HMAC-SHA256` + Anti-Replay):** Signs every HTTP attempt with `X-VortexMQ-Signature: t={timestamp},v1={hmacSha256}` over `{timestamp}.{taskId}.{body}` in [`HmacSigner.kt`](src/main/kotlin/com/vortexmq/domain/policy/HmacSigner.kt).

5. **Distributed Observability (`W3C traceparent`, Prometheus & SSE):**
   - Propagates W3C `traceId` from task ingestion across delayed and retried HTTP attempts (generating a unique child span per attempt).
   - Exposes native **Prometheus** metrics at `GET /metrics`, JSON metrics at `GET /api/v1/metrics`, Kubernetes probes at `/api/v1/health/live` & `/api/v1/health/ready`, and real-time **Server-Sent Events (SSE)** at `GET /api/v1/events/stream`.

---

## Tech Stack

| Component | Technology |
|---|---|
| Language & Runtime | **Kotlin 2.1.21** on **JDK 21** |
| HTTP Server & Push Client | **Ktor 3.1.3** (Netty server + CIO client) & **Kotlinx Coroutines 1.10** |
| Persistence & Migrations | **SQLite 3.49 (WAL mode)**, **JetBrains Exposed 0.61**, **HikariCP 6.3**, **Flyway 11.8** |
| Observability | **W3C Trace Context**, **Prometheus Text Exposition 0.0.4**, **SSE**, **Logback** |
| License | **Apache License 2.0** |

---

## Documentation (`docs/`)

Full technical documentation is published at [k-wrk.github.io/vortexmq](https://k-wrk.github.io/vortexmq/) and stored in [`docs/`](docs/):

- [**Production Deployment Guide (`docs/production-guide.md`)**](docs/production-guide.md) — Environment variables, security checklist, Docker & Kubernetes deployment, SQLite WAL backups, and v0.2+ PostgreSQL roadmap.
- [**REST API, Auth & SSE Reference (`docs/api-reference.md`)**](docs/api-reference.md) — Endpoints, API key auth headers, health probes, secret masking, and injected push headers.
- [**Dashboard & Chaos Studio (`docs/dashboard-guide.md`)**](docs/dashboard-guide.md) — Visual tour of the 6-screen embedded Control Plane and 8 Chaos Lab scenarios.
- [**Operations & Test Suite (`docs/operations-and-testing.md`)**](docs/operations-and-testing.md) — Graceful shutdown, Prometheus scraping, and JUnit 5 test coverage.
- [**Architecture Master Guide (`docs/ARCHITECTURE.md`)**](docs/ARCHITECTURE.md) & **6 ADRs**:
  - [ADR-001: Hexagonal Architecture, Push vs. Pull Orchestration & Little's Law](docs/ADR-001-hexagonal-and-push-orchestration.md)
  - [ADR-002: At-Least-Once Delivery, Tombstones & Lease Reaper](docs/ADR-002-at-least-once-tombstones-and-leases.md)
  - [ADR-003: Two-Layer Resilience — Exponential Backoff (`maxDoublings`), Circuit Breaker & DLQ](docs/ADR-003-resilience-backoff-and-circuit-breaker.md)
  - [ADR-004: Hybrid Reactive Scheduler & SQLite WAL Persistence](docs/ADR-004-reactive-scheduler-and-sqlite-wal.md)
  - [ADR-005: Zero-Trust Security (`HMAC-SHA256`) & Distributed Observability (`W3C traceparent`, Prometheus & SSE)](docs/ADR-005-zero-trust-hmac-and-distributed-tracing.md)
  - [ADR-006: Cooperative Backpressure (`Retry-After`), Priority Scheduling & Graceful In-Flight Draining](docs/ADR-006-cooperative-backpressure-priority-and-graceful-drain.md)

---

## Running from Source

### 1. Run Automated Tests (Unit + Integration)

```bash
./gradlew test
```

### 2. Start the Ktor Server + Web Dashboard in Dev Mode

```bash
VORTEXMQ_MODE=dev ./gradlew run
```

By default the server listens on `http://localhost:8080`:
- **Control Plane & Chaos Studio (6 Screens):** `http://localhost:8080/`
- **Prometheus Metrics:** `http://localhost:8080/metrics`
- **JSON Metrics:** `http://localhost:8080/api/v1/metrics`
- **Real-Time SSE Stream:** `http://localhost:8080/api/v1/events/stream`
- **Health Probes:** `http://localhost:8080/api/v1/health/live` and `/api/v1/health/ready`

### 3. Preview Documentation Locally (Zensical)

```bash
uvx zensical serve
```
