# Control Plane Guide

VortexMQ ships with an embedded **Control Plane** served at `/`: a Vue 3 + Vite single-page app built into the server's static resources and styled with the Ruby / Bordeaux theme (light and dark). This guide explains how the console works, every screen in detail, and how to operate the same workflows from the terminal.

![VortexMQ Control Plane Overview](assets/diagrams/control-plane-overview.svg)

---

## 1. How the Control Plane Works

### Runtime architecture

- The UI source lives in `ui/` (Vue 3, TypeScript, Pinia, Vue Router, Tailwind CSS v4 + DaisyUI 5).
- `npm --prefix ui run build` produces the bundle in `src/main/resources/static/`, which Ktor serves at `/` (`staticResources` in production, `staticFiles` from disk in `dev` mode).
- Routing is hash-based (`#/overview`, `#/queues`, `#/queues/:name`, `#/tasks`, `#/failures`, `#/schedules`, `#/access`, `#/system`) so no server-side SPA fallback is required.
- The UI has no separate backend: it talks to the same `/api/v1/*` REST API and `/metrics` endpoint documented in the [API Reference](api-reference.md).

### Live data model

The Control Plane keeps itself current with two complementary mechanisms:

1. **Polling (every 2 seconds)** — `GET /api/v1/queues`, `GET /api/v1/metrics`, `GET /api/v1/metrics/timeseries?minutes=60`, and `GET /api/v1/failures` feed the Overview and Failures screens. Other screens poll their own endpoints every 2.5–3 seconds while visible.
2. **Server-Sent Events (SSE)** — the **Live activity** drawer opens a streaming `GET /api/v1/events/stream` connection. The app reads the stream with `fetch()` (not `EventSource`) so it can send the `X-API-Key` header or rely on the session cookie; API keys are no longer accepted in the query string. Incoming events also trigger a debounced refresh of the dashboard data.

Both mechanisms stop while signed out and resume after login.

### Authentication

In `production` mode the Control Plane blocks all API-backed screens until you sign in:

- **Superadmin** — email/password login (`POST /api/v1/auth/login`) sets an `HttpOnly; SameSite=Lax` session cookie (`vortexmq_session`) that also authenticates the SSE stream.
- **API key** — paste any static (`VORTEXMQ_API_KEYS`) or managed `vmq_live_*` key. It is kept in `sessionStorage` for the tab and sent as `X-API-Key`.
- A `401` from any request clears the stored key and reopens the sign-in dialog.
- In `dev` mode without credentials, the console opens directly with seeded demo queues.
- **Sign out** (bottom of the sidebar) posts `/api/v1/auth/logout` and clears the stored API key.

### Layout

- **Collapsible left sidebar** — grouped into **Monitor** (`Overview`), **Manage** (`Queues`, `Tasks`, `Failures`, `Schedules`), and **System** (`Access`, `System`). Collapse state and light/dark theme are persisted in `localStorage`.
- **Header** — page title/subtitle, **Live activity** button (opens the activity slide-over; the status dot reflects stream health), and the light/dark theme toggle.
- **Toasts** — feedback for every action, including backend error messages.

---

## 2. Screen-by-Screen Guide

### Overview (`#/overview`)

The Overview answers one question first: **does anything need attention right now?**

1. **Needs attention** — derived automatically from live data:
   - `Deliveries are paused` (critical) — a queue's circuit breaker is `OPEN`. The CTA **Resume now** calls `POST /api/v1/queues/{name}/reset-circuit`.
   - `Queue is paused` (critical) — the queue itself was paused; the CTA resumes it.
   - `N tasks gave up` (critical) — a failure group with at least 5 dead-letter tasks; the CTA opens **Failures**.
   - `N failed tasks` (warning) — dead letters below the grouping threshold.
   - `Failure rate rose to X% in the last 15 min` (warning) — computed by comparing the last 15 one-minute buckets with the previous 15.
   - `Queue is at max concurrency` (warning) — `inFlightCount >= maxConcurrentDispatches`.
   - One item per queue: a critical item replaces warnings for that queue, and multiple warnings for the same queue are merged into one. When nothing is wrong, the panel collapses to a quiet green "All queues are healthy" line.
2. **Metric tiles** — each tile shows the current value, a sparkline, and its time window:
   - **Deliveries per second** — dispatches in the last 5 one-minute buckets, divided by seconds.
   - **Success rate** — successful dispatches ÷ all dispatches in the last 60 minutes (falls back to all-time counters when the window is empty).
   - **Average response time** — dispatches-weighted average latency over the same window.
   - **Waiting to be sent** — sum of `scheduledCount` across queues.
3. **Queues table** — sorted with problems first (paused/circuit-open, `PAUSED`, failed tasks, then the rest). Shows status, in-progress usage bar vs max concurrency, waiting/succeeded counts, and the configured rate limit. Click a row to open the queue detail.
4. **Recent activity** — a slide-over opened from **Live activity** in the header; it merges recent dispatch attempts with live SSE events and keeps the latest 80 items.

### Queues (`#/queues`) and Queue detail (`#/queues/:name`)

- **Queue cards** show status, circuit state, delivery settings, and four counters (Waiting, In progress, Succeeded, Failed). Actions: **Details**, **Tasks**, **Edit**, **Pause / Resume**, **Resume deliveries** (only when the circuit is not `CLOSED`), and **Delete** (confirmation required).
- **Create / Edit queue** dialog groups every setting under plain-English headings with live preview:
  - **Delivery** — requests per second, burst allowance, max concurrent requests.
  - **Retries** — max attempts (`-1` = unlimited), first/max retry delay in seconds, retry delay growth (doublings), non-retryable status codes, and a live **retry schedule preview** computed from the same two-phase backoff formula the engine uses.
  - **Failure handling** — pause deliveries after N consecutive failures, resume after N seconds, alert webhook for failed tasks.
  - **Security & duplicate protection** — request signing secret (HMAC-SHA256), bearer token for the destination, duplicate-protection window. Secrets come back masked as `***`; leaving the mask untouched preserves the stored secret on `PATCH`.
- **Queue detail** (`#/queues/payments-push`) — header with status, circuit state, quick actions, and five counters (Waiting, In progress, Succeeded, Failed, Protected task IDs). Tabs:
  - **Overview** — behaviour summary plus the backend's `backoffSchedulePreview`.
  - **Tasks** — up to 100 recent tasks for the queue; click a row for the task inspector.
  - **Failures** — failure groups for this queue with the same confirmed retry flow as the Failures screen.
  - **Settings** — read-only view of every stored setting, grouped the same way as the edit dialog.

### Tasks (`#/tasks`)

- Pick a queue, then filter by state with plain labels: **All**, **Waiting** (`SCHEDULED`), **Sending** (`DISPATCHING`), **Succeeded**, **Failed** (`DEAD_LETTER`), **Canceled**, and **Rejected duplicates**.
- Search filters by task ID or destination URL. **+ New Task** enqueues a task with an optional task ID (duplicate protection), method, priority, delay, timeout, destination URL, and JSON payload. In demo mode the destination is prefilled with the built-in mock worker.
- Per-task actions: **Inspect** (row click or button), **Run** (waits-scheduled tasks), **Replay** (failed/canceled), **Cancel** (confirmation required).
- Bulk actions in the toolbar: **Retry all failed** (`POST .../replay-dlq`) and **Delete all waiting** (`POST .../purge`), both with confirmation.
- **Rejected duplicates** lists active tombstones (`taskName`, created, expiry) — these are task IDs blocked from reuse with `HTTP 409` until their duplicate-protection window expires.
- **Task inspector** slide-over shows the state, priority, attempt counters, **Trace ID** (`traceparent`), created time, last HTTP status, next attempt/completed time, last error, payload, and the full **attempt history** with outcome badges, duration, status, error message, and per-attempt trace ID.

### Failures (`#/failures`)

- Groups every dead-letter task across all queues by **destination URL + error** (`HTTP 503`, `Connection timeout`, …), showing queue, task count, and last-seen time.
- Expand a group to see individual task IDs, attempt counts, when each gave up, and the last error.
- **Retry all N** on a group calls `POST /api/v1/queues/{queue}/tasks/replay-batch` with that group's task IDs; **Retry all failed** does the same for every group. Both ask for confirmation and warn that a still-failing endpoint will fail again.
- **Paused deliveries** lists queues whose circuit breaker is `OPEN` with a **Resume now** button (`reset-circuit`).

### Schedules (`#/schedules`)

- Lists recurring schedules with expression + timezone, state badge, next run (relative), and destination. Create or edit from the dialog (`name`, target queue, cron or `@every` expression, timezone, HTTP method, priority, timeout, destination URL, optional JSON payload).
- Actions: **Trigger** (immediate run via `POST /api/v1/schedules/{name}:trigger`), **Edit**, **Pause / Resume** (`PATCH` state), **Delete** (confirmation required).

### Access (`#/access`)

- **Issue managed API key** — name + permission checkboxes: `Send tasks` (`tasks:write`), `Read queues` (`queues:read`), `Manage queues` (`queues:write`), `Manage schedules` (`schedules:write`), `Full admin`. The `vmq_live_*` secret is shown once in a banner with a **Copy** button.
- **Active API keys** — name, prefix, permissions, created, last used, and **Revoke** (confirmation required). Static environment keys are counted in the subtitle.

### System (`#/system`)

- **Prometheus metrics** — raw `GET /metrics` text with a **Copy /metrics** button.
- **Demo scenarios** *(only when `VORTEXMQ_DEMO_MODE=true` or `VORTEXMQ_MODE=dev`)* — pick a queue and run:
  1. **Healthy burst (10 tasks)** — exercises rate limit and concurrency.
  2. **Transient failure → recovery** — worker fails twice with 503, then succeeds.
  3. **Retry-After (429)** — worker returns 429 with `Retry-After: 4s`.
  4. **Pause deliveries and fail** — five HTTP 500 tasks trip the circuit breaker.
- **Mock worker deliveries** *(demo only)* — recent requests received by `/api/v1/mock-worker`, including signature status (`Valid` / `Invalid` / `Signed` / `Unsigned`), trace ID, note, and a **Clear logs** button.

### Plain-language glossary

The console deliberately translates API field names into operational language:

| Console label | API / engine concept |
|---|---|
| Rate limit — requests per second | `rateLimits.maxDispatchesPerSecond` |
| Burst allowance | `rateLimits.maxBurstSize` |
| Max concurrent requests | `rateLimits.maxConcurrentDispatches` |
| First / max retry delay | `minBackoffMs` / `maxBackoffMs` |
| Retry delay growth | `maxDoublings` |
| Max attempts | `retryConfig.maxAttempts` |
| Don't retry on these status codes | `retryConfig.nonRetryableStatusCodes` |
| Pause deliveries after N consecutive failures | `circuitBreakerConfig.failureThreshold` |
| Resume deliveries after | `circuitBreakerConfig.openDurationMs` |
| Alert webhook for failed tasks | `deadLetterConfig.webhookUrl` |
| Duplicate-protection window | `tombstoneTtlMs` |
| Waiting / Sending / Failed / Canceled | `SCHEDULED` / `DISPATCHING` / `DEAD_LETTER` / `CANCELED` |
| Rejected duplicates | Tombstones (`HTTP 409` dedup keys) |
| Paused / Testing recovery / Healthy | Circuit breaker `OPEN` / `HALF_OPEN` / `CLOSED` |
| Trace ID | `traceparent` (W3C Trace Context) |

---

## 3. Operating From the Terminal

### Running and building

| Task | Command |
|---|---|
| Install UI dependencies | `just ui-install` (or `npm --prefix ui ci`) |
| Build the UI into `src/main/resources/static` | `just ui-build` (or `npm --prefix ui run build`) |
| Run app in dev mode (builds UI first) | `just dev` |
| Run app in production-like mode locally | `just prod` |
| Vite dev server with live reload (proxies `/api`, `/metrics` to `:8080`) | `just ui-dev` |
| Run backend test suite | `just test` |
| Build the fat JAR (includes UI build) | `just build` |
| Build Docker demo container | `just docker-demo` |
| Build docs site | `just docs-build` |

Without `just`, the equivalent from-source flow is:

```bash
npm --prefix ui ci
npm --prefix ui run build
VORTEXMQ_MODE=dev ./gradlew run
```

If `src/main/resources/static/` is empty (for example on a fresh clone before building the UI), the server starts but `/` returns no page — run `just ui-build` or build the Docker image, which builds the UI in its own stage.

### Driving the same workflows with cURL

Sign in and keep the session cookie (used by the console too):

```bash
curl -s -c cookies.txt -X POST http://localhost:8080/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"admin@vortexmq.local","password":"my-local-super-secret-pass"}'
```

Live dashboard data (session cookie or `X-API-Key` header):

```bash
# Queues with live stats
curl -s -b cookies.txt http://localhost:8080/api/v1/queues | jq

# 60 one-minute metric buckets for sparklines/trends
curl -s -b cookies.txt "http://localhost:8080/api/v1/metrics/timeseries?minutes=60" | jq

# Dead-letter tasks grouped by destination + error
curl -s -b cookies.txt http://localhost:8080/api/v1/failures | jq

# Retry a specific group returned by /api/v1/failures
curl -s -b cookies.txt -X POST \
  http://localhost:8080/api/v1/queues/billing-sync/tasks/replay-batch \
  -H "Content-Type: application/json" \
  -d '{"taskNames":["order-9021","order-9022"]}' | jq
```

SSE stream — pass credentials via header or cookie (query-string `api_key` is no longer supported):

```bash
curl -N -H "X-API-Key: $VMQ_API_KEY" http://localhost:8080/api/v1/events/stream
```

Demo mode mock worker + DLQ receiver:

```bash
curl -s -X POST http://localhost:8080/api/v1/mock-worker?status=200&delayMs=100 \
  -H "Content-Type: application/json" -d '{"ping":true}' | jq
curl -s http://localhost:8080/api/v1/mock-worker/logs | jq
```

---

## 4. Troubleshooting

- **Blank page at `/`** — the UI bundle was not built. Run `just ui-build` (or `cd ui && npm ci && npm run build`); in Docker the `ui-builder` stage handles this.
- **Sign-in dialog on every request** — in production, `VORTEXMQ_SUPERADMIN_EMAIL`/`PASSWORD` (or `VORTEXMQ_DEPLOY_CONFIG`) must be configured, or provide an API key. A `401` resets the stored key by design.
- **`403 FORBIDDEN_SCOPE`** — the API key lacks the scope for that action (for example, managing API keys needs `admin`; editing queues needs `queues:write`).
- **Live activity dot stays yellow** — the SSE stream is reconnecting every 2 seconds; check `/api/v1/events/stream` status and credentials (headers/cookie, not query string).
- **Light/dark mode or sidebar state resets** — the browser blocked `localStorage` or you are in a private window; defaults are light theme and expanded sidebar.
- **Metrics tiles show zero** — `/api/v1/metrics/timeseries` needs at least one dispatch in the last hour; the snapshot counters still populate success rate and latency when the window is empty.
