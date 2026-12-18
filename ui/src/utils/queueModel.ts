import type {
  BackoffStepPreview,
  FailureGroupResponse,
  MetricBucket,
  MetricsSnapshotResponse,
  MetricsTimeseriesResponse,
  QueueResponse,
  TaskAttempt,
  VortexRealtimeEvent
} from '../services/apiTypes'

export type Tone = 'neutral' | 'good' | 'warning' | 'critical'

export interface QueueSummary {
  name: string
  running: boolean
  deliveriesPaused: boolean
  pauseReason: string | null
  resumesInMs: number | null
  inProgress: number
  maxConcurrent: number
  waiting: number
  succeeded: number
  failed: number
  canceled: number
  rateLimitPerSecond: number
  availableTokens: number
  consecutiveFailures: number
  failureThreshold: number
  openUntilMs: number | null
  circuitState: 'CLOSED' | 'OPEN' | 'HALF_OPEN'
  raw: QueueResponse
}

export interface AttentionItem {
  id: string
  queue: string
  severity: 'critical' | 'warning'
  title: string
  detail: string
  actionLabel: string
  action: 'resume-circuit' | 'resume-queue' | 'review' | 'open-queue'
}

export interface MetricTileModel {
  id: string
  label: string
  value: string
  sublabel: string
  points: number[]
  tone: Tone
}

export interface ActivityItem {
  id: string
  atMs: number
  queue: string
  sentence: string
  tone: Tone
}

export interface FailureGroupModel {
  id: string
  queue: string
  method: string
  url: string
  errorLabel: string
  lastSeenMs: number
  taskNames: string[]
  tasks: FailureGroupResponse['tasks']
}

export function toQueueSummary(response: QueueResponse): QueueSummary {
  const { queue, stats } = response
  const breaker = stats.circuitBreaker
  const deliveriesPaused = breaker.state === 'OPEN'
  const openUntilMs = breaker.openUntilMs ?? null
  const consecutive = breaker.consecutiveFailures
  const threshold = breaker.failureThreshold || queue.circuitBreakerConfig.failureThreshold
  return {
    name: queue.name,
    running: queue.state === 'RUNNING',
    deliveriesPaused,
    pauseReason: deliveriesPaused ? `${consecutive} of ${threshold} consecutive failures` : null,
    resumesInMs: deliveriesPaused && openUntilMs ? Math.max(0, openUntilMs - Date.now()) : null,
    inProgress: stats.inFlightCount,
    maxConcurrent: queue.rateLimits.maxConcurrentDispatches,
    waiting: stats.scheduledCount,
    succeeded: stats.succeededCount,
    failed: stats.deadLetterCount,
    canceled: stats.canceledCount,
    rateLimitPerSecond: queue.rateLimits.maxDispatchesPerSecond,
    availableTokens: stats.availableTokens,
    consecutiveFailures: consecutive,
    failureThreshold: threshold,
    openUntilMs,
    circuitState: breaker.state,
    raw: response
  }
}

export function toFailureGroupModel(group: FailureGroupResponse): FailureGroupModel {
  return {
    id: `${group.queueName}:${group.method}:${group.url}:${group.errorLabel}`,
    queue: group.queueName,
    method: group.method,
    url: group.url,
    errorLabel: group.errorLabel,
    lastSeenMs: group.lastSeenAtMs,
    taskNames: group.tasks.map(task => task.taskName),
    tasks: group.tasks
  }
}

function bucketFailureRate(bucket: MetricBucket): number {
  return bucket.dispatches > 0 ? (bucket.failures / bucket.dispatches) * 100 : 0
}

function windowRange(buckets: MetricBucket[], startOffsetFromEnd: number, endOffsetFromEnd: number): MetricBucket[] {
  const end = buckets.length - startOffsetFromEnd
  const start = Math.max(0, buckets.length - endOffsetFromEnd)
  return buckets.slice(start, Math.max(start, end))
}

function aggregateFailureRate(buckets: MetricBucket[]): number {
  const dispatches = buckets.reduce((sum, bucket) => sum + bucket.dispatches, 0)
  if (dispatches === 0) return 0
  const failures = buckets.reduce((sum, bucket) => sum + bucket.failures, 0)
  return (failures / dispatches) * 100
}

export function buildAttention(
  queues: QueueSummary[],
  groups: FailureGroupModel[],
  timeseries: MetricsTimeseriesResponse | null
): AttentionItem[] {
  const byQueue = new Map<string, AttentionItem>()

  const add = (item: AttentionItem) => {
    const existing = byQueue.get(item.queue)
    if (!existing) {
      byQueue.set(item.queue, item)
      return
    }
    if (existing.severity === 'critical') return
    if (item.severity === 'critical') {
      byQueue.set(item.queue, item)
      return
    }
    byQueue.set(item.queue, { ...existing, detail: `${existing.detail} ${item.detail}` })
  }

  for (const queue of queues) {
    if (queue.deliveriesPaused) {
      const wait = queue.resumesInMs !== null ? `in ${Math.ceil(queue.resumesInMs / 1000)}s` : 'shortly'
      add({
        id: `paused-${queue.name}`,
        queue: queue.name,
        severity: 'critical',
        title: 'Deliveries are paused',
        detail: `${queue.pauseReason}. VortexMQ will try again ${wait}.`,
        actionLabel: 'Resume now',
        action: 'resume-circuit'
      })
    } else if (!queue.running) {
      add({
        id: `stopped-${queue.name}`,
        queue: queue.name,
        severity: 'critical',
        title: 'Queue is paused',
        detail: 'New tasks are accepted, but nothing is delivered until you resume it.',
        actionLabel: 'Resume queue',
        action: 'resume-queue'
      })
    }
  }

  for (const group of groups) {
    if (group.tasks.length >= 5) {
      add({
        id: `gaveup-${group.id}`,
        queue: group.queue,
        severity: 'critical',
        title: `${group.tasks.length} tasks gave up`,
        detail: `${group.method} ${group.url} returned ${group.errorLabel}.`,
        actionLabel: 'Review failures',
        action: 'review'
      })
    }
  }

  for (const queue of queues) {
    if (queue.failed > 0 && !groups.some(group => group.queue === queue.name && group.tasks.length >= 5)) {
      add({
        id: `failed-${queue.name}`,
        queue: queue.name,
        severity: 'warning',
        title: `${queue.failed} failed tasks`,
        detail: 'Tasks gave up after all retries and are waiting for review.',
        actionLabel: 'Review',
        action: 'review'
      })
    }
  }

  if (timeseries && timeseries.buckets.length >= 4) {
    const buckets = timeseries.buckets
    const latest = aggregateFailureRate(windowRange(buckets, 0, 15))
    const previous = aggregateFailureRate(windowRange(buckets, 15, 30))
    if (latest >= 10 && (previous === 0 || latest >= previous * 3)) {
      add({
        id: 'failure-trend',
        queue: 'all queues',
        severity: 'warning',
        title: `Failure rate rose to ${Math.round(latest)}% in the last 15 min`,
        detail: `Up from ${Math.round(previous)}%.`,
        actionLabel: 'Review failures',
        action: 'review'
      })
    }
  }

  for (const queue of queues) {
    if (queue.maxConcurrent > 0 && queue.inProgress >= queue.maxConcurrent) {
      add({
        id: `saturated-${queue.name}`,
        queue: queue.name,
        severity: 'warning',
        title: 'Queue is at max concurrency',
        detail: `${queue.inProgress} of ${queue.maxConcurrent} slots in use, so new deliveries are waiting.`,
        actionLabel: 'Open queue',
        action: 'open-queue'
      })
    }
  }

  return [...byQueue.values()].sort((a, b) => (a.severity === b.severity ? 0 : a.severity === 'critical' ? -1 : 1))
}

export function buildMetricTiles(
  snapshot: MetricsSnapshotResponse | null,
  timeseries: MetricsTimeseriesResponse | null,
  queues: QueueSummary[]
): MetricTileModel[] {
  const buckets = timeseries?.buckets ?? []
  const recent = buckets.slice(-5)
  const windowDispatches = buckets.reduce((sum, bucket) => sum + bucket.dispatches, 0)
  const windowSuccesses = buckets.reduce((sum, bucket) => sum + bucket.successes, 0)
  const windowLatencySum = buckets.reduce((sum, bucket) => sum + bucket.averageLatencyMs * bucket.dispatches, 0)

  const recentDispatches = recent.reduce((sum, bucket) => sum + bucket.dispatches, 0)
  const perSecond = recent.length > 0 ? recentDispatches / (recent.length * 60) : 0

  const outcomes = snapshot?.dispatchesByOutcome ?? {}
  const outcomeTotal = Object.values(outcomes).reduce((sum, value) => sum + value, 0)
  const successRate = windowDispatches > 0
    ? (windowSuccesses / windowDispatches) * 100
    : outcomeTotal > 0
      ? ((outcomes.SUCCESS ?? 0) / outcomeTotal) * 100
      : 0

  const averageLatency = windowDispatches > 0
    ? windowLatencySum / windowDispatches
    : (snapshot?.averageDispatchLatencyMs ?? 0)

  const waitingTotal = queues.reduce((sum, queue) => sum + queue.waiting, 0)

  const successTrend = buckets.map(bucket => (bucket.dispatches > 0 ? (bucket.successes / bucket.dispatches) * 100 : successRate))

  return [
    {
      id: 'throughput',
      label: 'Deliveries per second',
      value: perSecond.toFixed(perSecond < 10 ? 1 : 0),
      sublabel: 'last 5 min',
      points: buckets.map(bucket => bucket.dispatches / 60),
      tone: 'neutral'
    },
    {
      id: 'success',
      label: 'Success rate',
      value: `${successRate.toFixed(1)}%`,
      sublabel: 'last 60 min',
      points: successTrend,
      tone: successRate >= 98 ? 'good' : successRate >= 90 ? 'warning' : 'critical'
    },
    {
      id: 'latency',
      label: 'Average response time',
      value: `${Math.round(averageLatency)}ms`,
      sublabel: 'last 60 min',
      points: buckets.map(bucket => bucket.averageLatencyMs),
      tone: 'neutral'
    },
    {
      id: 'waiting',
      label: 'Waiting to be sent',
      value: waitingTotal.toLocaleString('en-US'),
      sublabel: `across ${queues.length} ${queues.length === 1 ? 'queue' : 'queues'}`,
      points: [],
      tone: 'neutral'
    }
  ]
}

export function eventTone(type: string): Tone {
  switch (type) {
    case 'TASK_SUCCEEDED':
      return 'good'
    case 'TASK_INGESTED':
    case 'SCHEDULE_TRIGGERED':
      return 'neutral'
    case 'TASK_RETRY':
    case 'TOMBSTONE_REJECTED':
    case 'CIRCUIT_STATE_CHANGED':
      return 'warning'
    case 'TASK_DLQ':
      return 'critical'
    default:
      return 'neutral'
  }
}

export function toActivityItem(event: VortexRealtimeEvent): ActivityItem {
  return {
    id: `sse-${event.id}`,
    atMs: event.timestampMs,
    queue: event.queueName || 'system',
    sentence: event.message,
    tone: eventTone(event.type)
  }
}

export function toAttemptActivity(attempt: TaskAttempt): ActivityItem {
  const base = {
    id: `attempt-${attempt.id}`,
    atMs: attempt.startedAtMs,
    queue: attempt.queueName
  }
  if (attempt.outcome === 'SUCCESS') {
    return { ...base, sentence: `Task ${attempt.taskName} delivered — ${attempt.statusCode ?? 200} OK in ${attempt.durationMs}ms`, tone: 'good' }
  }
  if (attempt.outcome === 'RETRY_SCHEDULED') {
    return { ...base, sentence: `Task ${attempt.taskName} failed — retry scheduled (attempt ${attempt.attemptNumber})`, tone: 'warning' }
  }
  if (attempt.outcome === 'MOVED_TO_DLQ') {
    return { ...base, sentence: `Task ${attempt.taskName} gave up after ${attempt.attemptNumber} attempts`, tone: 'critical' }
  }
  return { ...base, sentence: `Lease expired for ${attempt.taskName} — task recovered`, tone: 'warning' }
}

export function taskStateLabel(state: string): string {
  return ({
    SCHEDULED: 'Waiting',
    DISPATCHING: 'Sending',
    SUCCEEDED: 'Succeeded',
    DEAD_LETTER: 'Failed',
    CANCELED: 'Canceled'
  } as Record<string, string>)[state] ?? state
}

export function taskStateTone(state: string): Tone {
  return ({
    SCHEDULED: 'neutral',
    DISPATCHING: 'neutral',
    SUCCEEDED: 'good',
    DEAD_LETTER: 'critical',
    CANCELED: 'neutral'
  } as Record<string, Tone>)[state] ?? 'neutral'
}

export function attemptOutcomeLabel(outcome: string): string {
  return ({
    SUCCESS: 'Delivered',
    RETRY_SCHEDULED: 'Retry scheduled',
    MOVED_TO_DLQ: 'Gave up',
    LEASE_EXPIRED: 'Lease expired'
  } as Record<string, string>)[outcome] ?? outcome
}

export function attemptOutcomeTone(outcome: string): Tone {
  return ({
    SUCCESS: 'good',
    RETRY_SCHEDULED: 'warning',
    MOVED_TO_DLQ: 'critical',
    LEASE_EXPIRED: 'warning'
  } as Record<string, Tone>)[outcome] ?? 'neutral'
}

export function circuitLabel(state: string): string {
  return ({
    CLOSED: 'Healthy',
    OPEN: 'Paused',
    HALF_OPEN: 'Testing recovery'
  } as Record<string, string>)[state] ?? state
}

export function hmacLabel(status: string): string {
  return ({
    VERIFIED: 'Valid',
    INVALID: 'Invalid',
    SIGNED: 'Signed',
    UNSIGNED: 'Unsigned'
  } as Record<string, string>)[status] ?? status
}

export function previewBackoff(config: {
  minBackoffMs: number
  maxBackoffMs: number
  maxDoublings: number
  maxAttempts: number
}): BackoffStepPreview[] {
  const totalAttempts = config.maxAttempts > 0 ? config.maxAttempts - 1 : 12
  const steps = Math.min(12, Math.max(0, totalAttempts))
  const result: BackoffStepPreview[] = []
  for (let retryIndex = 0; retryIndex < steps; retryIndex++) {
    const phase = retryIndex <= config.maxDoublings ? 'EXPONENTIAL' : 'LINEAR'
    const delay = retryDelayMs(config, retryIndex)
    result.push({ retryIndex, attemptNumber: retryIndex + 2, phase, baseDelayMs: delay })
  }
  return result
}

export function retryDelayMs(config: {
  minBackoffMs: number
  maxBackoffMs: number
  maxDoublings: number
}, retryIndex: number): number {
  const minBackoff = config.minBackoffMs
  const maxBackoff = Math.max(config.maxBackoffMs, minBackoff)
  const maxDoublings = Math.min(30, Math.max(0, config.maxDoublings))
  const raw = retryIndex <= maxDoublings
    ? minBackoff * Math.pow(2, retryIndex)
    : minBackoff * Math.pow(2, maxDoublings) * (retryIndex - maxDoublings + 1)
  return Math.min(maxBackoff, Math.max(minBackoff, raw))
}
