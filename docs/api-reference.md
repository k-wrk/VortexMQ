# REST API, Authentication, Headers & SSE Reference

All operational routes in VortexMQ are served under the `/api/v1` prefix, native Prometheus metrics are exposed at `/metrics`, and the live **OpenAPI 3.1** specification & interactive **Swagger UI** are served at `/openapi.json` and `/docs`.

---

## 1. Authentication, API Keys & Secret Masking

### Superadmin Session & API Keys

In `production` mode, every `/api/v1/*` endpoint (except public health and auth endpoints) accepts any of the following credentials:

| Method | Header / Cookie / Query | Example |
|---|---|---|
| **Superadmin Cookie** | `Cookie: vortexmq_session=<token>` | Issued by `POST /api/v1/auth/login` (`HttpOnly; SameSite=Lax`) |
| **Bearer Token** | `Authorization: Bearer <key>` | `-H "Authorization: Bearer vmq_live_..."` |
| **API Key Header** | `X-API-Key: <key>` | `-H "X-API-Key: vmq_live_..."` |

Both **managed database API keys** (`vmq_live_*`, created via `POST /api/v1/api-keys`) and **static environment API keys** (`VORTEXMQ_API_KEYS`) are accepted. See [Authentication & API Keys](authentication.md) for the full lifecycle.

| Method | Path | Description |
|---|---|---|
| `GET` | `/openapi.json` | Machine-readable OpenAPI 3.1 specification |
| `GET` | `/docs` | Interactive Swagger UI |
| `POST` | `/api/v1/auth/login` | Superadmin login (sets `vortexmq_session` HttpOnly cookie) |
| `POST` | `/api/v1/auth/logout` | Invalidates session and clears cookie |
| `GET` | `/api/v1/auth/me` | Returns current authenticated identity |
| `GET` | `/api/v1/api-keys` | List managed API keys |
| `POST` | `/api/v1/api-keys` | Issue a new `vmq_live_*` key (secret returned once) |
| `DELETE` | `/api/v1/api-keys/{id}` | Revoke a managed API key immediately |
| `GET` | `/api/v1/schedules` | List recurring Cron schedules |
| `POST` | `/api/v1/schedules` | Create a recurring Cron schedule (see [Cron Schedules](schedules.md)) |
| `GET` | `/api/v1/schedules/{name}` | Inspect a Cron schedule |
| `PATCH` | `/api/v1/schedules/{name}` | Update schedule expression, target, or state (`ACTIVE`/`PAUSED`) |
| `DELETE` | `/api/v1/schedules/{name}` | Delete a Cron schedule |
| `POST` | `/api/v1/schedules/{name}:trigger` | Trigger a Cron schedule immediately |

!!! note "Public Endpoints"
    The following endpoints never require authentication so reverse proxies, healthchecks, and the embedded Control Plane login gate can inspect instance state:

    - `GET /api/v1/health`, `GET /api/v1/health/live`, `GET /api/v1/health/ready`
    - `GET /api/v1/auth/status`, `POST /api/v1/auth/login`, `POST /api/v1/auth/logout`, `GET /api/v1/auth/me`
    - `GET /openapi.json`, `GET /docs`
    - `GET /metrics` — public only when `VORTEXMQ_METRICS_PUBLIC=true` (defaults to `false` in `production`, `true` in `dev`).
    - Static Control Plane assets under `/`.

Invalid or missing credentials return **`401 Unauthorized`**:

```json
{
  "error": "UNAUTHORIZED",
  "code": 401,
  "message": "Authentication required. Sign in via the Control Plane or provide 'Authorization: Bearer <api_key>' / 'X-API-Key: <api_key>'.",
  "timestampMs": 1795365821690
}
```

### Automatic Secret Masking

Queue credentials (`pushAuthConfig.hmacSecret` and `pushAuthConfig.bearerToken`) are **write-only** through the API. Whenever a queue is returned by `GET /api/v1/queues`, `GET /api/v1/queues/{name}`, `POST /api/v1/queues`, or `PATCH /api/v1/queues/{name}`, any non-blank secret is automatically replaced with `"***"`:

```json
"pushAuthConfig": {
  "hmacSecret": "***",
  "bearerToken": null
}
```

---

## 2. Health, Readiness & Auth Status

| Method | Endpoint | Auth Required | Description |
|---|---|---|---|
| `GET` | `/api/v1/health` | No | Service name, version (`1.0.1`), active mode (`PRODUCTION` / `DEV`), and timestamp |
| `GET` | `/api/v1/health/live` | No | **Liveness probe** — returns `200 OK` (`{"status":"LIVE","version":"1.0.1"}`) while the JVM/Ktor process is responsive |
| `GET` | `/api/v1/health/ready` | No | **Readiness probe** — returns `200 OK` (`READY`) when SQLite is healthy and the scheduler is accepting claims; returns `503 Service Unavailable` (`NOT_READY`) during shutdown/draining or database failure |
| `GET` | `/api/v1/auth/status` | No | Reports `{ "authEnabled": true, "demoMode": false, "mode": "PRODUCTION", "version": "1.0.1" }` |

---

## 3. Queues

| Method | Endpoint | Description |
|---|---|---|
| `GET` | `/api/v1/queues` | Lists all queues with real-time stats (`inFlightCount`, `availableTokens`, `circuitBreaker`) and backoff schedule preview |
| `POST` | `/api/v1/queues` | Creates a new queue with Rate Limit, Retry, Circuit Breaker, HMAC, and DLQ policies |
| `GET` | `/api/v1/queues/{name}` | Full details, masked secrets, and live metrics for a queue |
| `PATCH` | `/api/v1/queues/{name}` | Updates limits, backoff, Circuit Breaker, or `hmacSecret` live without restarting |
| `POST` | `/api/v1/queues/{name}:pause` *(or `/pause`)* | Pauses new dispatches (continues accepting new tasks at ingestion) |
| `POST` | `/api/v1/queues/{name}:resume` *(or `/resume`)* | Resumes dispatches immediately and wakes the Scheduler |
| `POST` | `/api/v1/queues/{name}:purge` *(or `/purge`)* | Cancels all `SCHEDULED` tasks in the queue |
| `POST` | `/api/v1/queues/{name}:replay-dlq` *(or `/replay-dlq`)* | Batch-requeues all `DEAD_LETTER` tasks in the queue |
| `POST` | `/api/v1/queues/{name}:reset-circuit` *(or `/reset-circuit`)* | Manually resets the queue's Circuit Breaker to `CLOSED` |
| `POST` | `/api/v1/queues/{queueName}/tasks/replay-batch` | Replays a selected list of failed task IDs (`{"taskNames":[...]}`) |
| `GET` | `/api/v1/queues/{name}/tombstones` | Lists active *Tombstones* blocking duplicate creation (`HTTP 409`) |
| `DELETE` | `/api/v1/queues/{name}` | Deletes the queue and its associated records |

### Example: Create a Fully Configured Queue

=== "cURL"

    ```bash
    curl -X POST http://localhost:8080/api/v1/queues \
      -H "Authorization: Bearer YOUR_API_KEY" \
      -H "Content-Type: application/json" \
      -d '{
        "name": "orders-dispatch",
        "rateLimits": {
          "maxDispatchesPerSecond": 10.0,
          "maxBurstSize": 5,
          "maxConcurrentDispatches": 3
        },
        "retryConfig": {
          "maxAttempts": 4,
          "minBackoffMs": 1000,
          "maxBackoffMs": 16000,
          "maxDoublings": 2,
          "nonRetryableStatusCodes": [400, 422],
          "respectRetryAfterHeader": true
        },
        "circuitBreakerConfig": {
          "enabled": true,
          "failureThreshold": 5,
          "openDurationMs": 15000
        },
        "pushAuthConfig": {
          "hmacSecret": "vortex-hmac-secret-orders-2026"
        },
        "deadLetterConfig": {
          "webhookUrl": "https://hooks.example.com/vortexmq-dlq"
        },
        "tombstoneTtlMs": 3600000
      }'
    ```

=== "Response (201 Created)"

    ```json
    {
      "queue": {
        "name": "orders-dispatch",
        "state": "RUNNING",
        "rateLimits": {
          "maxDispatchesPerSecond": 10.0,
          "maxBurstSize": 5,
          "maxConcurrentDispatches": 3
        },
        "pushAuthConfig": {
          "hmacSecret": "***",
          "bearerToken": null
        }
      },
      "stats": {
        "scheduledCount": 0,
        "inFlightCount": 0,
        "availableTokens": 5.0,
        "circuitBreaker": {
          "state": "CLOSED",
          "consecutiveFailures": 0,
          "failureThreshold": 5
        }
      }
    }
    ```

---

## 4. Tasks, Priorities & Batch Ingestion

| Method | Endpoint | Description |
|---|---|---|
| `POST` | `/api/v1/queues/{q}/tasks` | Schedules a new task (checks *Tombstone*, validates target URL against SSRF policy, and captures/generates W3C `traceparent`) |
| `POST` | `/api/v1/queues/{q}/tasks/batch` | Batch ingestion of up to `VORTEXMQ_MAX_BATCH_SIZE` tasks (default `500`) in a single request |
| `GET` | `/api/v1/queues/{q}/tasks?state=...` | Lists tasks ordered by `priority DESC, scheduleTimeMs ASC` |
| `GET` | `/api/v1/queues/{q}/tasks/{taskName}` | Returns task metadata plus full `attempts` history (Waterfall) |
| `POST` | `/api/v1/queues/{q}/tasks/{taskName}:run` *(or `/run`)* | Forces immediate dispatch of a future-scheduled task |
| `POST` | `/api/v1/queues/{q}/tasks/{taskName}:replay` *(or `/replay`)* | Reprocesses a `DEAD_LETTER` or `CANCELED` task |
| `DELETE` | `/api/v1/queues/{q}/tasks/{taskName}` | Cancels the task while preserving its deduplication *Tombstone* |

### Example: Create a Task with `CRITICAL` Priority and W3C `traceparent`

```bash
curl -X POST http://localhost:8080/api/v1/queues/payments-push/tasks \
  -H "X-API-Key: YOUR_API_KEY" \
  -H "Content-Type: application/json" \
  -H "traceparent: 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01" \
  -d '{
    "name": "order-9021-capture",
    "priority": 20,
    "delaySeconds": 0,
    "dispatchDeadlineMs": 15000,
    "httpRequest": {
      "method": "POST",
      "url": "https://worker.example.com/payments/capture",
      "body": "{\"orderId\": 9021, \"amount\": 249.90}"
    }
  }'
```

!!! warning "Tombstone Deduplication (`HTTP 409 Conflict`)"
    If you re-submit a task with the same `name` (`order-9021-capture`) within the queue's `tombstoneTtlMs` window, the API returns **`409 Conflict`** with error code `TASK_ALREADY_EXISTS_TOMBSTONE` — even if the original task has already succeeded or been canceled.

### Example: Batch Ingestion with Mixed Priorities

```bash
curl -X POST http://localhost:8080/api/v1/queues/payments-push/tasks/batch \
  -H "Authorization: Bearer YOUR_API_KEY" \
  -H "Content-Type: application/json" \
  -d '{
    "tasks": [
      {
        "name": "batch-report-low-1",
        "priority": -10,
        "httpRequest": { "method": "POST", "url": "https://worker.example.com/reports" }
      },
      {
        "name": "otp-critical-1",
        "priority": 20,
        "httpRequest": { "method": "POST", "url": "https://worker.example.com/otp" }
      }
    ]
  }'
```

---

## 5. Headers Injected on Outbound HTTP Push Dispatches

Every request dispatched by `KtorHttpTaskExecutor` to a target worker automatically includes:

| Header | Example | Purpose |
|---|---|---|
| `X-VortexMQ-QueueName` | `payments-push` | Origin queue name |
| `X-VortexMQ-TaskName` | `order-9021-capture` | Task name/ID within the queue |
| `X-VortexMQ-TaskId` | `payments-push:order-9021-capture` | Globally unique key (worker-side idempotency) |
| `X-VortexMQ-TaskPriority` | `20` | Task priority weight |
| `X-VortexMQ-TaskRetryCount` | `0`, `1`, `2`... | Retry count in the current cycle (`0` = 1st attempt) |
| `X-VortexMQ-TaskExecutionCount` | `1`, `2`, `3`... | Cumulative execution count (including DLQ replays) |
| `X-VortexMQ-TaskETA` | `1795365821690` | Scheduled epoch milliseconds for the attempt |
| `traceparent` | `00-4bf92f...4736-6fae9eab02c6d624-01` | W3C Trace Context *Child Span* unique to this attempt |
| `X-VortexMQ-Trace-Id` | `4bf92f3577b34da6a3ce929d0e0e4736` | 32-char Trace ID carried from ingestion |
| `X-VortexMQ-Signature` | `t=1795365834284,v1=28726cf...` | `HMAC-SHA256` signature over `{t}.{taskId}.{body}` (when `hmacSecret` is configured) |

---

## 6. Observability, SSE & Demo Mock Worker

| Method | Endpoint | Description |
|---|---|---|
| `GET` | `/metrics` | Native metrics in **Prometheus Text Exposition Format (`0.0.4`)** |
| `GET` | `/api/v1/metrics` | JSON snapshot of global metrics |
| `GET` | `/api/v1/metrics/timeseries` | Per-minute metric buckets for sparklines and failure-rate trends (`?minutes=60`, 1–120) |
| `GET` | `/api/v1/attempts/recent` | Recent dispatch attempts across all queues (`?limit=1..100`) |
| `GET` | `/api/v1/failures` | Dead-letter tasks grouped by destination URL + error across all queues |
| `GET` | `/api/v1/events/stream` | **Server-Sent Events (SSE)** streaming real-time events (`TASK_INGESTED`, `TASK_SUCCEEDED`, `TASK_RETRY`, `TASK_DLQ`, `CIRCUIT_STATE_CHANGED`, `TOMBSTONE_REJECTED`). Authenticate via session cookie or `X-API-Key`/`Authorization` header; query-string keys are not accepted. |
| `POST` | `/api/v1/mock-worker` | *(Demo mode only)* Built-in worker simulator supporting `?status=`, `?delayMs=`, `?failTimes=`, `?retryAfterSeconds=`, and `HMAC-SHA256` verification |
| `POST` | `/api/v1/mock-dlq-webhook` | *(Demo mode only)* Built-in receiver for Dead Letter Queue webhook notifications |

!!! info "Demo Endpoints in Production"
    `/api/v1/mock-worker` and `/api/v1/mock-dlq-webhook` are **disabled by default in `production` mode** (`VORTEXMQ_DEMO_MODE=false`) and are only mounted when `VORTEXMQ_DEMO_MODE=true` or `VORTEXMQ_MODE=dev`.
