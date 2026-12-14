# Changelog

All notable changes to **VortexMQ** are documented in this file.

## [1.0.0] — 2026-12-14

### Added
- **Superadmin Authentication (`vortexmq-deploy.json` & Env Vars)** — Email/password login (`POST /api/v1/auth/login`, `POST /api/v1/auth/logout`, `GET /api/v1/auth/me`) backed by SHA-256 hashed sessions in SQLite (`admin_sessions`) with `HttpOnly; SameSite=Lax` cookies.
- **Managed API Keys (`vmq_live_*`)** — Create, list, and instantly revoke service API keys via Control Plane or REST (`GET/POST/DELETE /api/v1/api-keys`) with SHA-256 hashing and `lastUsedAt` tracking.
- **Recurring Cron Schedules** — Zero-dependency 5-field cron parser + IANA timezones + `@hourly`, `@daily`, `@weekly`, `@monthly`, `@yearly`, `@every <N><s|m|h>` presets (`GET/POST/PATCH/DELETE /api/v1/schedules`, `POST /api/v1/schedules/{name}:trigger`) with idempotent task enqueueing.
- **OpenAPI 3.1 & Swagger UI** — Built-in `GET /openapi.json` specification and interactive Swagger UI at `GET /docs`.
- **Flyway Migration `V2__admin_auth_keys_and_schedules.sql`** — Schema for `admin_sessions`, `api_keys`, and `schedules`.
- **Ruby / Bordeaux Control Plane Redesign** — New faceted Ruby Octahedron brand identity, Light/Dark mode, Superadmin login modal, and dedicated **Cron Schedules** & **API Keys** screens.
- **Documentation & Production Guides** — Editorial Zensical docs in Ruby/Bordeaux, custom SVG architecture diagrams, **Litestream → Cloudflare R2** backup & restore guide, and **Konvey** deployment guide.

### Core Engine (Consolidated in v1.0.0)
- Event-driven HTTP Push scheduler with SQLite WAL persistence and Flyway migrations.
- Per-queue Token Bucket rate limiter, concurrency semaphore, exponential-to-linear backoff, and `Retry-After` handling.
- Per-queue 3-state Circuit Breaker (`CLOSED → OPEN → HALF_OPEN`).
- Transactional Tombstone deduplication (`HTTP 409`), Dead Letter Queue + DLQ webhooks, and Lease Reaper crash recovery.
- Zero-Trust HMAC-SHA256 webhook signing, W3C `traceparent` child span propagation, SSRF protection, and graceful in-flight draining.
