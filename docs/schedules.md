# Cron Schedules

VortexMQ v1.0.1 combines **Cloud Tasks** (HTTP push queues) with **Cloud Scheduler** (recurring cron jobs) in the same single binary.

Each schedule targets an existing queue, so recurring jobs automatically inherit that queue's **Token Bucket rate limits**, **exponential backoff retries**, **Circuit Breaker**, **HMAC-SHA256 signing**, **W3C tracing**, and **Dead Letter Queue**.

---

## Supported Cron Expressions

VortexMQ includes a zero-dependency 5-field cron parser with timezone support (`IANA` zone IDs like `UTC` or `America/Sao_Paulo`):

| Format | Example | Meaning |
| :--- | :--- | :--- |
| 5-field cron | `*/5 * * * *` | Every 5 minutes |
| 5-field weekdays | `30 9 * * 1-5` | Monday–Friday at 09:30 |
| Preset `@hourly` | `@hourly` | Top of every hour (`0 * * * *`) |
| Preset `@daily` | `@daily` | Midnight every day (`0 0 * * *`) |
| Preset `@weekly` | `@weekly` | Sundays at 00:00 (`0 0 * * 0`) |
| Preset `@monthly` | `@monthly` | 1st of every month at 00:00 |
| Preset `@yearly` | `@yearly` | Jan 1st at 00:00 |
| Fixed interval | `@every 30s`, `@every 5m`, `@every 2h` | Fixed wall-clock interval (min `5s`) |

---

## Creating a Schedule

```bash
curl -X POST http://localhost:8080/api/v1/schedules \
  -H "Authorization: Bearer vmq_live_..." \
  -H "Content-Type: application/json" \
  -d '{
    "name": "nightly-billing-reconcile",
    "queueName": "payments-push",
    "cronExpression": "0 3 * * *",
    "timezone": "America/Sao_Paulo",
    "priority": 10,
    "httpRequest": {
      "method": "POST",
      "url": "https://api.example.com/internal/reconcile",
      "headers": { "X-Job-Source": "vortexmq-cron" },
      "body": "{\"scope\":\"daily\"}"
    }
  }'
```

### Idempotent Execution

When a schedule becomes due, `TaskSchedulerEngine` enqueues a task with a deterministic name `sched-<scheduleName>-<epochSeconds>`. Because VortexMQ enforces transactional Tombstone deduplication, a schedule slot is guaranteed to enqueue at most once even across restarts.

---

## Managing Schedules

| Method | Endpoint | Description |
| :--- | :--- | :--- |
| `GET` | `/api/v1/schedules` | List all configured schedules. |
| `POST` | `/api/v1/schedules` | Create a new recurring Cron schedule. |
| `GET` | `/api/v1/schedules/{name}` | Inspect a schedule (`nextRunAtMs`, `lastRunAtMs`, `lastTaskId`). |
| `PATCH` | `/api/v1/schedules/{name}` | Update expression, timezone, HTTP target, or `state` (`ACTIVE` / `PAUSED`). |
| `DELETE` | `/api/v1/schedules/{name}` | Delete a schedule. |
| `POST` | `/api/v1/schedules/{name}:trigger` | Enqueue an immediate one-off run without altering the regular schedule cadence. |

### Pause / Resume a Schedule

```bash
curl -X PATCH http://localhost:8080/api/v1/schedules/nightly-billing-reconcile \
  -H "Authorization: Bearer vmq_live_..." \
  -H "Content-Type: application/json" \
  -d '{"state": "PAUSED"}'
```

### Trigger Immediately

```bash
curl -X POST http://localhost:8080/api/v1/schedules/nightly-billing-reconcile:trigger \
  -H "Authorization: Bearer vmq_live_..."
```
