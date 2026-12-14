# Operations & Testing

---

## Health Probes

All health endpoints are publicly accessible without authentication:

| Endpoint | Purpose | Success Response |
| :--- | :--- | :--- |
| `GET /api/v1/health` | Service summary (`version`, `mode`, `status`, `timestampMs`) | `200 OK` |
| `GET /api/v1/health/live` | Liveness probe (process alive) | `200 OK` (`LIVE`) |
| `GET /api/v1/health/ready` | Readiness probe (verifies SQLite connection + active Scheduler loop) | `200 OK` (`READY`) / `503` |

---

## Prometheus Metrics

Scrape `GET /metrics` (authenticated in `production` unless `VORTEXMQ_METRICS_PUBLIC=true`):

- `vortexmq_tasks_ingested_total`
- `vortexmq_tasks_dispatched_total{outcome="SUCCEEDED|RETRYING|MOVED_TO_DLQ|..."}`
- `vortexmq_task_dispatch_duration_ms_sum` / `_count`
- `vortexmq_tombstone_collisions_total`
- `vortexmq_queue_in_flight`
- `vortexmq_queue_circuit_breaker_state`

---

## Running the Test Suite

VortexMQ targets **Java 21** and includes full unit + integration test suites covering SQLite WAL persistence, Flyway migrations (`V1`, `V2`), Token Bucket, Circuit Breaker, Lease Reaper, Graceful Drain, SSRF protection, Superadmin Auth, Managed API Keys, Cron Schedules, and OpenAPI:

```bash
./gradlew test --no-daemon
```

### Key Test Suites

- `CronExpressionTest` — 5-field cron parsing, IANA timezones, `@hourly`/`@daily`/`@every` presets, validation.
- `V1FeaturesIntegrationTest` — End-to-end Superadmin login cookie, Managed API key creation/use/revocation, Cron Schedule CRUD + `:trigger`, and `/openapi.json` + `/docs`.
- `VortexApiIntegrationTest` — Queue CRUD, Task ingestion, batch ingestion, Tombstone 409 deduplication, DLQ replay.
- `ProductionHardeningTest` — Strict production config validation, API key auth, SSRF IP blocking, retention pruning.
- `RetryPolicyEvaluatorTest` & `TokenBucketTest` — Exponential-to-linear backoff math and rate limiting.
- `GracefulShutdownDrainTest` & `LeaseReaperTest` — In-flight HTTP draining on shutdown and crash recovery.
