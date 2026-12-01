---
date: 2026-12-01
authors:
  - k-wrk
categories:
  - Release
  - Changelog
slug: vortexmq-0-1-0-release
---

# VortexMQ v0.1.0 — First Production-Ready Open-Source Release

We are excited to announce **VortexMQ `v0.1.0`**, our first production-ready open-source release under the **Apache License 2.0**.

VortexMQ is a self-hosted, single-binary **HTTP Push Task Queue** inspired by Google Cloud Tasks, powered by **Kotlin 2.1**, **Ktor 3.1**, **JDK 21 LTS**, **Flyway**, and **SQLite WAL**.

<!-- more -->

## Highlights

### Production Security Hardening
- **Constant-Time API Key Authentication (`VORTEXMQ_API_KEYS`)**: Supports `Authorization: Bearer <key>` and `X-API-Key: <key>` headers, multi-key zero-downtime rotation, and fail-fast startup in `production` mode.
- **SSRF Protection (`TargetUrlValidator`)**: Blocks loopback, RFC1918 private networks, link-local / cloud metadata (`169.254.169.254`), CGNAT, and IPv6 ULA targets by default in production, with optional HTTPS-only enforcement (`VORTEXMQ_REQUIRE_HTTPS_TARGETS`) and host allowlists (`VORTEXMQ_ALLOWED_TARGET_HOSTS`).
- **Secret Masking**: `hmacSecret` and `bearerToken` are automatically masked as `"***"` in API responses and preserved on `PATCH`.
- **Demo Mode Isolation**: Sample queue seeding and `/api/v1/mock-worker` endpoints are gated behind `VORTEXMQ_DEMO_MODE=true` (disabled by default in production).

### Persistence, Operations & Reliability
- **Flyway Migrations**: Versioned SQLite WAL schema management (`V1__initial_schema.sql`).
- **Automated Retention Pruning**: Periodic cleanup of terminal tasks (`SUCCEEDED`, `CANCELED`, `DEAD_LETTER`) configured via `VORTEXMQ_RETENTION_COMPLETED_HOURS` and `VORTEXMQ_RETENTION_DLQ_HOURS`.
- **Kubernetes Health Probes**: Dedicated `/api/v1/health/live` and `/api/v1/health/ready` endpoints plus Netty graceful drain aligned with `VORTEXMQ_DRAIN_TIMEOUT_MS`.
- **Embedded English Control Plane**: 6-screen frosted-mint Web UI with built-in API key login modal.

### Quickstart with Docker

```bash
docker run -d --name vortexmq \
  -p 8080:8080 \
  -e VORTEXMQ_MODE=production \
  -e VORTEXMQ_API_KEYS=change-me-strong-secret \
  -v vortexmq_data:/data \
  ghcr.io/k-wrk/vortexmq:0.1.0
```

## Links
- [Production Deployment Guide](../../production-guide.md)
- [REST API & SSE Reference](../../api-reference.md)
- [GitHub Releases](https://github.com/k-wrk/VortexMQ/releases)
