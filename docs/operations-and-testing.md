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
- `vortexmq_tasks_tombstone_rejected_total`
- `vortexmq_circuit_breaker_trips_total`
- `vortexmq_dispatches_total{outcome="SUCCESS|RETRY_SCHEDULED|MOVED_TO_DLQ|LEASE_EXPIRED"}`
- `vortexmq_dispatch_duration_ms_sum` / `vortexmq_dispatch_duration_ms_count`
- `vortexmq_queue_tasks{queue,state}`
- `vortexmq_queue_inflight{queue}`
- `vortexmq_queue_available_tokens{queue}`
- `vortexmq_queue_circuit_state{queue}` (`0=CLOSED`, `1=HALF_OPEN`, `2=OPEN`)

The Control Plane also consumes JSON observability endpoints:

- `GET /api/v1/metrics` — global snapshot counters and average latency
- `GET /api/v1/metrics/timeseries?minutes=60` — per-minute buckets used for sparklines and failure-rate trends
- `GET /api/v1/failures` — dead-letter tasks grouped by destination URL + error
- `GET /api/v1/attempts/recent?limit=35` — recent dispatch attempts across queues
- `GET /api/v1/events/stream` — live SSE events (cookie or `X-API-Key` header)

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
