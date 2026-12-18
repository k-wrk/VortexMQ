# Changelog

All notable changes to **VortexMQ** are documented in this file.

## [1.0.1] — 2026-12-18

### Added
- **Vue 3 + Vite Control Plane** — Replaced the vanilla JS dashboard with a Vue 3 / TypeScript / Pinia / Vue Router SPA in `ui/`, built into `src/main/resources/static/`, with collapsible sidebar, persisted light/dark theme, and a live-activity slide-over.
- **Health-first Overview** — "Needs attention" panel derived from live circuit state, paused queues, dead-letter groups, concurrency saturation, and windowed failure-rate trends; metric tiles with sparklines; queues table sorted by problems first.
- **Grouped Failures triage** — `GET /api/v1/failures` groups dead-letter tasks across queues by destination + error; `POST /api/v1/queues/{queueName}/tasks/replay-batch` replays selected groups with confirmation.
- **Windowed metrics** — in-memory per-minute metric buckets in `VortexMetricsRegistry` exposed at `GET /api/v1/metrics/timeseries?minutes=60`.
- **Queue detail pages** — `#/queues/:name` with Overview / Tasks / Failures / Settings tabs, grouped plain-language settings, live retry-schedule preview, and queue deletion with confirmation.
- **Plain-language configuration forms** — `QueueFormModal` labels, units, hints, bearer-token support, and retry schedule preview; Schedules create/edit modal; scoped API key creation UI with permission checkboxes.
- **Task inspector** — attempt history with Trace ID, status, duration, and error; "Rejected duplicates" tab replaces Tombstones jargon.
- **Docs & diagrams** — expanded Control Plane Guide including terminal/curl workflows and a new Control Plane overview diagram.

### Changed
- UI language standardized to English; backend SSE events, retry/DLQ reasons, mock-worker notes, and Prometheus HELP strings translated from Portuguese.
- Live activity now streams via `fetch()`; `api_key` query-string auth for `/api/v1/events/stream` removed (use session cookie or `X-API-Key` / `Authorization` header).
- Build pipeline: `just ui-build` / Vite build outputs to `src/main/resources/static`; Dockerfile builds the UI in a Node stage; CI and release workflows build the UI before Gradle.
- Version bumped to 1.0.1 across build, docs, and UI.

### Fixed
- "Delivery success" and average latency KPIs now read the real metric fields (`dispatchesByOutcome`, `averageDispatchLatencyMs`).
- Destructive actions (delete queue/schedule, revoke key, cancel task, purge, replay-all) require confirmation.
- Removed the pre-built `daisyui.bundle.css` artifact; the Control Plane CSS is generated from the Vue build.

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
