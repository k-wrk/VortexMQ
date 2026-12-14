# Control Plane Guide

VortexMQ ships with a zero-build embedded Control Plane served directly at `/` in a clean **Ruby / Bordeaux** Light & Dark theme.

---

## Signing In

In `production` mode, opening `/` presents the **VortexMQ Control Plane** login dialog with two tabs:

- **Superadmin** — Sign in with `VORTEXMQ_SUPERADMIN_EMAIL` and `VORTEXMQ_SUPERADMIN_PASSWORD` (or `vortexmq-deploy.json`). Sets an `HttpOnly; SameSite=Lax` session cookie (`vortexmq_session`) that also authenticates the live SSE stream.
- **API Key** — Fallback authentication using any static or managed `vmq_live_*` API key.

In `dev` mode (`VORTEXMQ_MODE=dev`) without credentials configured, the Control Plane opens directly with demo queues seeded.

---

## The 8 Control Plane Screens

Navigate using the left floating icon rail (also synced via URL hash routes `#/overview`, `#/queues`, `#/schedules`, etc.):

1. **Overview (`#/overview`)** — Executive KPIs (ingested tasks, Token Bucket rate $\lambda$, average latency $W$, in-flight $L$), 6-axis Architecture Radar, 2xx Delivery Success Rate gauge, Circuit Breaker & Tombstone risk bars, and live dispatch latency distribution.
2. **Queues & Policies (`#/queues`)** — Create, edit, pause, resume, purge, or reset Circuit Breakers in real time. Includes an interactive **Exponential → Linear Backoff Curve Simulator**.
3. **Tasks Explorer (`#/tasks`)** — Search and filter tasks by state (`SCHEDULED`, `DISPATCHING`, `SUCCEEDED`, `DEAD_LETTER`, `CANCELED`), force immediate execution (`:run`), cancel, or open the **Execution Waterfall & W3C Span Inspector**.
4. **DLQ & Tombstones (`#/dlq`)** — Inspect terminal failures, replay individual or all Dead Letter tasks (`:replay` / `:replay-dlq`), and audit active HTTP `409` deduplication Tombstones.
5. **Chaos & Load Lab (`#/chaos`)** — *(Available when `VORTEXMQ_DEMO_MODE=true`)* One-click architectural test scenarios (rate-limit burst, Circuit Breaker trip, `Retry-After` backpressure, Tombstone 409 collision, DLQ webhook exhaustion) alongside the live **SSE Event Stream**.
6. **W3C Tracing & Prometheus (`#/observability`)** — Inspect signed Mock Worker deliveries (verifying HMAC-SHA256 headers and child `traceparent` spans) and view/copy raw Prometheus `/metrics`.
7. **Cron Schedules (`#/schedules`)** — Create, pause/resume, manually trigger (`:trigger`), and delete recurring 5-field Cron or `@every` HTTP push schedules.
8. **API Keys (`#/apikeys`)** — Issue scoped `vmq_live_*` Bearer API keys (with a copy-once secret banner), monitor `lastUsedAt`, and revoke compromised keys immediately.

---

## Built-in Swagger UI & Theme Toggle

- Click the **Document icon** in the bottom rail to open interactive **Swagger UI** at `/docs` (backed by `/openapi.json`).
- Click the **Sun / Moon** button to switch between Light and Dark themes (persisted in `localStorage`).
- Click the **Sign Out** button to invalidate your Superadmin session cookie.
