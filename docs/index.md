# VortexMQ — HTTP Push Task Queue

**VortexMQ** is a self-hosted, production-ready, open-source **HTTP Push Task Queue** inspired by **Google Cloud Tasks**, built with **Kotlin 2.1**, **Ktor 3.1**, **JDK 21**, **Coroutines**, **Flyway**, and **SQLite (JetBrains Exposed + HikariCP in WAL mode)**.

Designed to run as a lightweight, self-contained task orchestration service (single fat JAR or Docker image) while also serving as a practical reference architecture for **Software Architecture**, **Asynchronous Concurrency**, and **Distributed Systems**.

---

## Core Capabilities

| Architectural Pillar | VortexMQ Implementation | Reference |
|---|---|---|
| **Flow Control (Little's Law)** | Continuous Token Bucket ($\lambda$) + In-flight concurrency semaphore ($L$) | [ADR-001](ADR-001-hexagonal-and-push-orchestration.md) |
| **Deduplication & Crash Recovery** | Tombstone barrier (`HTTP 409`) + automatic Lease Reaper | [ADR-002](ADR-002-at-least-once-tombstones-and-leases.md) |
| **3-Layer Resilience** | 2-Phase Exponential Backoff (`maxDoublings`) + Circuit Breaker (`CLOSED/OPEN/HALF_OPEN`) + DLQ | [ADR-003](ADR-003-resilience-backoff-and-circuit-breaker.md) |
| **Hybrid Reactive Engine** | `Channel.CONFLATED` + `withTimeoutOrNull(nextWakeUpMs)` on SQLite `WAL` | [ADR-004](ADR-004-reactive-scheduler-and-sqlite-wal.md) |
| **Security & Observability** | Zero-Trust `HMAC-SHA256` + API Key Auth + SSRF protection + `W3C traceparent` + Prometheus `/metrics` + SSE | [ADR-005](ADR-005-zero-trust-hmac-and-distributed-tracing.md) |
| **Production Refinements** | Cooperative backpressure (`Retry-After`), Priority scheduling under contention & Graceful In-Flight Draining | [ADR-006](ADR-006-cooperative-backpressure-priority-and-graceful-drain.md) |

---

## 30-Second Quickstart

### Option A: Docker (Recommended)

=== "Production Mode"

    ```bash
    docker run -d --name vortexmq \
      -p 8080:8080 \
      -v vortexmq-data:/data \
      -e VORTEXMQ_MODE=production \
      -e VORTEXMQ_API_KEYS="replace-with-strong-random-key" \
      -e VORTEXMQ_DB_URL="jdbc:sqlite:/data/vortexmq.db" \
      ghcr.io/k-wrk/vortexmq:0.1.0
    ```

=== "Local Demo / Chaos Lab"

    ```bash
    docker run --rm -p 8080:8080 \
      -e VORTEXMQ_MODE=dev \
      ghcr.io/k-wrk/vortexmq:0.1.0
    ```

### Option B: Run from Source (JDK 21+)

=== "Linux / macOS"

    ```bash
    git clone https://github.com/k-wrk/VortexMQ.git
    cd vortexmq
    VORTEXMQ_MODE=dev ./gradlew run
    ```

=== "Windows (PowerShell)"

    ```powershell
    git clone https://github.com/k-wrk/VortexMQ.git
    cd vortexmq
    $env:VORTEXMQ_MODE="dev"; .\gradlew.bat run
    ```

In `dev` mode, VortexMQ automatically initializes `vortexmq.db` in `WAL` mode via Flyway migrations and seeds two sample queues (`payments-push` and `webhooks-high-throughput`) along with the built-in mock worker for experimentation.

### Access the Multi-Screen Control Plane

Open in your browser:

- **Control Plane (6 Screens):** `http://localhost:8080/`
- **Health Probes:** `http://localhost:8080/api/v1/health/live` & `http://localhost:8080/api/v1/health/ready`
- **Prometheus Metrics:** `http://localhost:8080/metrics`
- **Real-Time SSE Stream:** `http://localhost:8080/api/v1/events/stream`

### Preview Documentation Locally (Zensical)

```bash
uvx zensical serve
```

---

## Documentation Navigation Map

- [**Production Guide**](production-guide.md): Full environment variable reference, security checklist, Docker & Kubernetes deployment, SQLite WAL backup strategies, and v0.2+ PostgreSQL roadmap.
- [**Architecture & ADRs**](ARCHITECTURE.md): Deep dive into all 6 Architectural Decision Records with mathematical formulas, Mermaid diagrams, and engineering trade-offs.
- [**REST API & SSE Reference**](api-reference.md): All endpoints, API key authentication, health probes, secret masking, JSON payloads, HTTP status codes, and injected push headers (`X-VortexMQ-*`, `traceparent`, `X-VortexMQ-Signature`).
- [**Dashboard & Chaos Lab**](dashboard-guide.md): Visual tour of the 6 Control Plane screens and 8 one-click Chaos Studio scenarios.
- [**Operations & Testing**](operations-and-testing.md): Graceful shutdown, Prometheus scraping configuration, and JUnit 5 test suite coverage.
