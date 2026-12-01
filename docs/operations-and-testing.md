# Operations, Monitoring & Test Suite

For full production configuration, environment variables, security hardening, Kubernetes manifests, and SQLite WAL backup strategies, see the [**Production Deployment Guide**](production-guide.md).

---

## 1. Quick Runtime Configuration

VortexMQ loads all runtime configuration from environment variables with fail-fast validation at startup (`VortexConfig.fromEnvironment()`):

```bash
# Local development / Chaos Studio (no auth required)
VORTEXMQ_MODE=dev PORT=8080 ./gradlew run

# Production mode (requires VORTEXMQ_API_KEYS)
VORTEXMQ_MODE=production \
VORTEXMQ_API_KEYS="your-strong-random-key" \
PORT=9090 \
VORTEXMQ_DB_URL="jdbc:sqlite:./data/prod-vortex.db" \
./gradlew run
```

See the [Environment Variable Reference](production-guide.md#1-environment-variable-reference) for all 17 supported variables.

---

## 2. Graceful Shutdown & In-Flight Draining

On `SIGTERM` / `SIGINT`, Ktor triggers the `ApplicationStopped` hook, which executes [`TaskSchedulerEngine.stop(drainTimeoutMs)`](https://github.com/k-wrk/VortexMQ/blob/main/src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt) (default `15000` ms, configurable via `VORTEXMQ_DRAIN_TIMEOUT_MS`):

1. Stops claiming new tasks (`acceptingClaims = false`), causing `/api/v1/health/ready` to immediately return `503 Service Unavailable`.
2. Halts the Scheduler coordinator loop.
3. Waits up to `drainTimeoutMs` for all active in-flight HTTP dispatch coroutines (`activeWorkerJobs`) to receive responses and persist their final state in SQLite.
4. Cleanly closes the Ktor `HttpClient` and the `HikariDataSource` connection pool.

---

## 3. Prometheus Monitoring

Add the following scrape job to your `prometheus.yml` to collect global and per-queue metrics:

```yaml
scrape_configs:
  - job_name: "vortexmq"
    scrape_interval: 10s
    metrics_path: "/metrics"
    authorization:
      type: Bearer
      credentials: "YOUR_VORTEXMQ_API_KEY" # Omit if VORTEXMQ_METRICS_PUBLIC=true
    static_configs:
      - targets: ["vortexmq:8080"]
```

Key exported metrics:
- `vortexmq_tasks_ingested_total` (counter)
- `vortexmq_tasks_tombstone_rejected_total` (counter)
- `vortexmq_circuit_breaker_trips_total` (counter)
- `vortexmq_dispatches_total{outcome="SUCCESS|RETRY_SCHEDULED|MOVED_TO_DLQ|LEASE_EXPIRED"}` (counter)
- `vortexmq_dispatch_duration_ms_sum` and `vortexmq_dispatch_duration_ms_count`
- `vortexmq_queue_tasks{queue, state}` (gauge)
- `vortexmq_queue_inflight{queue}` (gauge)
- `vortexmq_queue_available_tokens{queue}` (gauge)
- `vortexmq_queue_circuit_state{queue}` (`0=CLOSED`, `1=HALF_OPEN`, `2=OPEN`)

---

## 4. Automated Test Suite (JUnit 5)

Run all unit and integration tests with:

```bash
./gradlew test
```

### Test Module Coverage

| Test File | Validated Scope |
|---|---|
| `BackoffAndRetryPolicyTest.kt` | Exact 2-phase Exponential/Linear Backoff formula (`maxDoublings`) and strict Cloud Tasks retry policy |
| `TokenBucketTest.kt` | Initial burst consumption and exact `waitMs` calculation via *Lazy Evaluation* |
| `CircuitBreakerHmacAndTracingTest.kt` | `CLOSED → OPEN → HALF_OPEN` transitions with single probe, `HMAC-SHA256` signing/tampering/anti-replay, and W3C `traceparent` propagation |
| `AdvancedBackendRefinementsTest.kt` | Cooperative `Retry-After` backpressure, fail-fast `nonRetryableStatusCodes`, `priority DESC` ordering under contention, and Graceful Shutdown In-Flight Drain |
| `TaskSchedulerAndPersistenceTest.kt` | Tombstone deduplication + TTL expiration, auto-recovery with backoff, and full `DEAD_LETTER` + Webhook + `:replay` lifecycle |
| `VortexMqApiIntegrationTest.kt` | End-to-end Ktor endpoint tests (`testApplication`), `HTTP 409 Conflict`, and `:pause` controls |
