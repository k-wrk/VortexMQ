# ADR-006: Cooperative Backpressure (`Retry-After`), Priority Scheduling & Graceful In-Flight Draining

- **Status:** Accepted and Implemented
- **Context:** Production refinements for downstream API cooperation, prioritization under contention, and zero-loss shutdowns.

---

## 1. Context and Problems

1. **Cooperative Backpressure (`HTTP 429` / `503` with `Retry-After`):**
   When a downstream worker or external API gateway responds `429 Too Many Requests` with a standard `Retry-After: 10` header, it is explicitly announcing when its rate-limit window reopens. If our `minBackoffMs` is `1000ms` (1s), ignoring `Retry-After` causes VortexMQ to waste attempts hitting a wall at seconds 1, 3, and 7 before the 10-second window even clears.
2. **Non-Retryable Errors (*Fail-Fast* via `nonRetryableStatusCodes`):**
   Although strict GCP Cloud Tasks retries every non-`2xx` status code, when a `400 Bad Request` or `422 Unprocessable Entity` indicates a permanent schema validation error, retrying 10 more times only clutters logs and delays DLQ alerting.
3. **Priority Inversion Under Contention (Head-of-Line Blocking):**
   If a queue rate-limited to `5 req/s` receives a batch of 500 heavy reporting jobs (`priority = LOW`), and 2 seconds later a critical 2FA/OTP task (`priority = CRITICAL`) arrives in the same queue, a strict FIFO queue would force the OTP to wait 100 seconds behind the reports.
4. **Abrupt Shutdown Interruptions (*In-Flight Aborts*):**
   During a rolling deploy or graceful restart (`SIGTERM`), terminating the JVM immediately while 5 HTTP calls are in flight (`DISPATCHING`) aborts those 5 calls mid-request and forces them to wait until the *Lease Reaper* expires `dispatchDeadlineMs` on the next boot.

---

## 2. Architectural Decisions

### 2.1. Honoring `Retry-After` + Optional `nonRetryableStatusCodes`
In [`KtorHttpTaskExecutor`](../src/main/kotlin/com/vortexmq/engine/HttpTaskExecutor.kt) and [`RetryPolicyEvaluator`](../src/main/kotlin/com/vortexmq/domain/policy/RetryPolicyEvaluator.kt):
- We parse the HTTP `Retry-After` response header into milliseconds (`retryAfterMs`).
- When `retryConfig.respectRetryAfterHeader == true`, the effective delay until the next attempt becomes:
  $$\text{effectiveDelayMs} = \min\left(\text{maxBackoffMs},\; \max(\text{calculatedBackoffMs}, \text{retryAfterMs})\right)$$
- If `statusCode in retryConfig.nonRetryableStatusCodes`, the evaluator immediately returns `MoveToDeadLetter("Fail-Fast: ...")` on the very first failure.

### 2.2. Priority Scheduling Among Due Tasks (`priority DESC, schedule_time_ms ASC`)
In [`SqliteTaskRepository.claimNextDueTask`](../src/main/kotlin/com/vortexmq/infrastructure/persistence/SqliteTaskRepository.kt):
- The `WHERE` clause still enforces `state = 'SCHEDULED' AND schedule_time_ms <= :nowMs` (a future-scheduled task **never** executes early simply because it has high priority).
- However, among all tasks that are **already due** (`schedule_time_ms <= nowMs`) and waiting for `TokenBucket` tokens or `inFlightCount` slots, the `ORDER BY` clause selects:
  ```sql
  ORDER BY priority DESC, schedule_time_ms ASC, created_at_ms ASC LIMIT 1
  ```
- This lets `CRITICAL (20)` and `HIGH (10)` tasks jump ahead of `NORMAL (0)` and `LOW (-10)` backlogs under rate contention.

### 2.3. Graceful Shutdown with In-Flight Draining
In [`TaskSchedulerEngine.stop(drainTimeoutMs)`](../src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt):
1. The volatile `acceptingClaims` flag flips to `false`, preventing new `claimNextDueTask` calls (and causing `/api/v1/health/ready` to return `503`).
2. The concurrent `activeWorkerJobs` set tracks every coroutine currently executing an outbound HTTP request.
3. `stop()` runs `withTimeoutOrNull(drainTimeoutMs) { activeWorkerJobs.toList().joinAll() }`, waiting for in-flight workers to receive their HTTP responses and persist `SUCCEEDED`, `SCHEDULED`, or `DEAD_LETTER` to SQLite before closing `HikariDataSource`.
