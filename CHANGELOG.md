# Changelog

All notable changes to VortexMQ are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.1.0] - 2026-12-01

### Added
- **Production Security Hardening**:
  - Constant-time API key authentication (`VORTEXMQ_API_KEYS`) supporting `Authorization: Bearer` and `X-API-Key` headers with multi-key rotation and fail-fast startup in `production` mode.
  - Outbound SSRF protection (`TargetUrlValidator`) blocking loopback, RFC1918 private networks, link-local / cloud metadata (`169.254.169.254`), CGNAT, and IPv6 ULA targets by default in production, plus optional HTTPS-only enforcement and host allowlists (`VORTEXMQ_ALLOWED_TARGET_HOSTS`).
  - Automatic secret masking for `hmacSecret` and `bearerToken` in queue API responses with secret preservation on `PATCH`.
  - Configurable CORS allowlist (`VORTEXMQ_CORS_ALLOWED_ORIGINS`), payload size limits (`VORTEXMQ_MAX_PAYLOAD_BYTES`), and batch size limits (`VORTEXMQ_MAX_BATCH_SIZE`).
  - Explicit demo mode gating (`VORTEXMQ_DEMO_MODE`) isolating sample queue seeding and `/api/v1/mock-worker` endpoints from production deployments.
- **Persistence, Reliability & Operations**:
  - Versioned SQLite WAL database migrations via **Flyway** (`V1__initial_schema.sql`).
  - Automated retention pruning for terminal tasks (`SUCCEEDED`, `CANCELED`, `DEAD_LETTER`) via `VORTEXMQ_RETENTION_COMPLETED_HOURS` and `VORTEXMQ_RETENTION_DLQ_HOURS`.
  - Kubernetes-ready health probes (`GET /api/v1/health/live`, `GET /api/v1/health/ready`) and `GET /api/v1/auth/status`.
  - Request correlation (`X-Request-Id` / MDC `call-id`) and Netty graceful drain aligned with `VORTEXMQ_DRAIN_TIMEOUT_MS`.
- **Core HTTP Push Engine**:
  - Event-driven scheduler with continuous Token Bucket ($\lambda$) and in-flight concurrency semaphore ($L$, Little's Law).
  - Transactional Tombstone deduplication (`HTTP 409`) and automatic Lease Reaper crash recovery.
  - 2-phase Exponential Backoff (`maxDoublings`), per-queue Circuit Breaker (`CLOSED`/`OPEN`/`HALF_OPEN`), cooperative `Retry-After` backpressure, priority scheduling, and Dead Letter Queue with signed webhooks.
  - Zero-Trust `HMAC-SHA256` request signing, W3C `traceparent` propagation, Prometheus `/metrics`, and live SSE event stream.
- **Packaging, CI/CD & Documentation**:
  - Upgraded runtime stack to **Kotlin 2.1**, **Ktor 3.1**, **JDK 21 LTS**, and **Gradle 8.14**.
  - Multi-stage non-root `Dockerfile`, `docker-compose.yml` (production), `docker-compose.demo.yml`, and GitHub Actions CI & multi-arch GHCR Release workflows.
  - Embedded 6-screen Control Plane UI in English with API key authentication modal.
  - Apache 2.0 governance (`LICENSE`, `NOTICE`, `CONTRIBUTING.md`, `SECURITY.md`, `CODE_OF_CONDUCT.md`) and English Zensical documentation with Production Guide.
