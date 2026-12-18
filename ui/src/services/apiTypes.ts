export type QueueState = 'RUNNING' | 'PAUSED'
export type CircuitBreakerState = 'CLOSED' | 'OPEN' | 'HALF_OPEN'

export interface RateLimits {
  maxDispatchesPerSecond: number
  maxBurstSize: number
  maxConcurrentDispatches: number
}

export interface RetryConfig {
  maxAttempts: number
  maxRetryDurationMs?: number | null
  minBackoffMs: number
  maxBackoffMs: number
  maxDoublings: number
  nonRetryableStatusCodes: number[]
  respectRetryAfterHeader: boolean
}

export interface CircuitBreakerConfig {
  enabled: boolean
  failureThreshold: number
  openDurationMs: number
}

export interface PushAuthConfig {
  hmacSecret?: string | null
  bearerToken?: string | null
}

export interface DeadLetterConfig {
  webhookUrl?: string | null
}

export interface Queue {
  name: string
  state: QueueState
  rateLimits: RateLimits
  retryConfig: RetryConfig
  circuitBreakerConfig: CircuitBreakerConfig
  pushAuthConfig: PushAuthConfig
  deadLetterConfig: DeadLetterConfig
  tombstoneTtlMs: number
  createdAtMs: number
  updatedAtMs: number
}

export interface CircuitBreakerSnapshot {
  state: CircuitBreakerState
  consecutiveFailures: number
  failureThreshold: number
  openUntilMs?: number | null
  probeInFlight: boolean
}

export interface QueueStats {
  queueName: string
  scheduledCount: number
  dispatchingCount: number
  succeededCount: number
  deadLetterCount: number
  canceledCount: number
  inFlightCount: number
  availableTokens: number
  nextScheduledAtMs?: number | null
  circuitBreaker: CircuitBreakerSnapshot
}

export interface BackoffStepPreview {
  retryIndex: number
  attemptNumber: number
  phase: string
  baseDelayMs: number
}

export interface QueueResponse {
  queue: Queue
  stats: QueueStats
  backoffSchedulePreview: BackoffStepPreview[]
  activeTombstonesCount: number
}

export interface CreateQueueRequest {
  name: string
  rateLimits: RateLimits
  retryConfig: RetryConfig
  circuitBreakerConfig: CircuitBreakerConfig
  pushAuthConfig: PushAuthConfig
  deadLetterConfig: DeadLetterConfig
  tombstoneTtlMs: number
}

export interface UpdateQueueRequest {
  rateLimits: RateLimits
  retryConfig: RetryConfig
  circuitBreakerConfig: CircuitBreakerConfig
  pushAuthConfig: PushAuthConfig
  deadLetterConfig: DeadLetterConfig
  tombstoneTtlMs: number
}

export interface BulkOperationResponse {
  queueName: string
  affectedCount: number
  message: string
}

export type TaskState = 'SCHEDULED' | 'DISPATCHING' | 'SUCCEEDED' | 'DEAD_LETTER' | 'CANCELED'
export type AttemptOutcome = 'SUCCESS' | 'RETRY_SCHEDULED' | 'MOVED_TO_DLQ' | 'LEASE_EXPIRED'

export interface HttpRequestSpec {
  method: string
  url: string
  headers: Record<string, string>
  body?: string | null
}

export interface Task {
  id: string
  queueName: string
  taskName: string
  state: TaskState
  httpRequest: HttpRequestSpec
  priority: number
  scheduleTimeMs: number
  dispatchDeadlineMs: number
  traceparent: string
  attemptCount: number
  totalExecutionCount: number
  firstAttemptAtMs?: number | null
  lastAttemptAtMs?: number | null
  leaseExpiresAtMs?: number | null
  lastErrorMessage?: string | null
  lastStatusCode?: number | null
  createdAtMs: number
  completedAtMs?: number | null
}

export interface TaskAttempt {
  id: number
  taskId: string
  queueName: string
  taskName: string
  attemptNumber: number
  startedAtMs: number
  finishedAtMs: number
  durationMs: number
  statusCode?: number | null
  responseSnippet?: string | null
  errorType?: string | null
  errorMessage?: string | null
  outcome: AttemptOutcome
  nextScheduleTimeMs?: number | null
  traceparent?: string | null
}

export interface TaskDetailResponse {
  task: Task
  attempts: TaskAttempt[]
}

export interface CreateTaskRequest {
  name?: string | null
  priority: number
  delaySeconds?: number | null
  dispatchDeadlineMs: number
  httpRequest: HttpRequestSpec
}

export interface BatchCreateTasksResponse {
  queueName: string
  createdCount: number
  rejectedCount: number
  createdTasks: Task[]
  errors: { taskName?: string | null; reason: string }[]
}

export interface TombstoneInfo {
  queueName: string
  taskName: string
  createdAtMs: number
  expiresAtMs: number
}

export interface QueueTombstonesResponse {
  queueName: string
  tombstones: TombstoneInfo[]
}

export interface FailureGroupResponse {
  queueName: string
  method: string
  url: string
  errorLabel: string
  lastSeenAtMs: number
  tasks: Task[]
}

export interface ReplayBatchRequest {
  taskNames: string[]
}

export type ScheduleState = 'ACTIVE' | 'PAUSED'

export interface Schedule {
  name: string
  queueName: string
  cronExpression: string
  timezone: string
  state: ScheduleState
  httpRequest: HttpRequestSpec
  priority: number
  dispatchDeadlineMs: number
  nextRunAtMs: number
  lastRunAtMs?: number | null
  lastTaskId?: string | null
  createdAtMs: number
  updatedAtMs: number
}

export interface CreateScheduleRequest {
  name: string
  queueName: string
  cronExpression: string
  timezone: string
  httpRequest: HttpRequestSpec
  priority: number
  dispatchDeadlineMs: number
}

export interface UpdateScheduleRequest {
  queueName?: string
  cronExpression?: string
  timezone?: string
  state?: ScheduleState
  httpRequest?: HttpRequestSpec
  priority?: number
  dispatchDeadlineMs?: number
}

export interface TriggerScheduleResponse {
  scheduleName: string
  task: Task
}

export interface ManagedApiKey {
  id: string
  name: string
  keyPrefix: string
  scopes: string[]
  createdAtMs: number
  revokedAtMs?: number | null
  lastUsedAtMs?: number | null
}

export interface ApiKeyListResponse {
  keys: ManagedApiKey[]
  staticKeysCount: number
}

export interface CreatedApiKey {
  apiKey: ManagedApiKey
  secretKey: string
}

export interface MetricsSnapshotResponse {
  tasksIngestedTotal: number
  tasksTombstoneRejectedTotal: number
  dispatchesByOutcome: Record<string, number>
  dispatchDurationCount: number
  dispatchDurationSumMs: number
  averageDispatchLatencyMs: number
  circuitBreakerTripsTotal: number
}

export interface MetricBucket {
  minuteStartMs: number
  dispatches: number
  successes: number
  failures: number
  averageLatencyMs: number
  ingested: number
}

export interface MetricsTimeseriesResponse {
  minutes: number
  buckets: MetricBucket[]
}

export interface MockWorkerLogEntry {
  id: number
  type: string
  timestampMs: number
  method: string
  uri: string
  responseStatus: number
  simulatedDelayMs: number
  retryAfterSeconds?: number | null
  priority: number
  traceparent?: string | null
  hmacStatus: string
  vortexHeaders: Record<string, string>
  bodySnippet?: string | null
  note: string
}

export interface VortexRealtimeEvent {
  id: number
  type: string
  queueName: string
  taskName?: string | null
  traceId?: string | null
  message: string
  timestampMs: number
}

export interface AuthStatusResponse {
  authEnabled: boolean
  dashboardLoginEnabled: boolean
  dashboardEnabled: boolean
  demoMode: boolean
  mode: string
  version: string
}

export interface AuthMeResponse {
  authenticated: boolean
  authType: string
  email?: string | null
  scopes: string[]
  authEnabled: boolean
  dashboardLoginEnabled: boolean
  version: string
}

export interface ApiErrorResponse {
  error: string
  code: number
  message: string
  timestampMs: number
}
