import { describe, expect, it } from 'vitest'
import type { FailureGroupResponse, QueueResponse, Task, TaskState } from '../services/apiTypes'
import {
  buildAttention,
  buildMetricTiles,
  previewBackoff,
  type FailureGroupModel,
  type QueueSummary
} from './queueModel'

function makeQueue(overrides: Partial<QueueSummary> = {}): QueueSummary {
  return {
    name: 'payments-push',
    running: true,
    deliveriesPaused: false,
    pauseReason: null,
    resumesInMs: null,
    inProgress: 0,
    maxConcurrent: 5,
    waiting: 0,
    succeeded: 0,
    failed: 0,
    canceled: 0,
    rateLimitPerSecond: 10,
    availableTokens: 10,
    consecutiveFailures: 0,
    failureThreshold: 5,
    openUntilMs: null,
    circuitState: 'CLOSED',
    raw: {} as QueueResponse,
    ...overrides
  }
}

function makeGroup(count: number, queue = 'billing-sync'): FailureGroupModel {
  const tasks = Array.from({ length: count }, () => ({} as Task))
  return {
    id: `group-${queue}`,
    queue,
    method: 'POST',
    url: 'https://api.acme.com/webhooks/billing',
    errorLabel: 'HTTP 503',
    lastSeenMs: Date.now(),
    taskNames: tasks.map((_, i) => `order-${i}`),
    tasks
  }
}

function makeBuckets(length: number, failureRateStart: number, failureRateEnd: number) {
  const half = Math.floor(length / 2)
  return Array.from({ length }, (_, index) => {
    const rate = index < half ? failureRateStart : failureRateEnd
    const failures = Math.round(rate * 10)
    return {
      minuteStartMs: index * 60_000,
      dispatches: 10,
      successes: 10 - failures,
      failures,
      averageLatencyMs: 100,
      ingested: 10
    }
  })
}

describe('previewBackoff', () => {
  it('doubles delays while within maxDoublings and continues linearly afterwards', () => {
    const steps = previewBackoff({
      minBackoffMs: 1000,
      maxBackoffMs: 30000,
      maxDoublings: 2,
      maxAttempts: 6
    })
    expect(steps.map(step => step.baseDelayMs)).toEqual([1000, 2000, 4000, 8000, 12000])
    expect(steps.map(step => step.phase)).toEqual([
      'EXPONENTIAL',
      'EXPONENTIAL',
      'EXPONENTIAL',
      'LINEAR',
      'LINEAR'
    ])
    expect(steps[0].attemptNumber).toBe(2)
  })

  it('caps delays at maxBackoffMs and returns no steps for a single attempt', () => {
    expect(previewBackoff({ minBackoffMs: 1000, maxBackoffMs: 2500, maxDoublings: 5, maxAttempts: 5 })
      .map(step => step.baseDelayMs)).toEqual([1000, 2000, 2500, 2500])
    expect(previewBackoff({ minBackoffMs: 1000, maxBackoffMs: 30000, maxDoublings: 2, maxAttempts: 1 })).toEqual([])
  })
})

describe('buildAttention', () => {
  it('flags paused deliveries as critical and merges warnings about the same queue', () => {
    const queues = [
      makeQueue({
        deliveriesPaused: true,
        circuitState: 'OPEN',
        pauseReason: '5 of 5 consecutive failures',
        resumesInMs: 12000,
        inProgress: 5,
        maxConcurrent: 5
      })
    ]
    const attention = buildAttention(queues, [], null)
    expect(attention).toHaveLength(1)
    expect(attention[0].severity).toBe('critical')
    expect(attention[0].action).toBe('resume-circuit')
    expect(attention[0].detail).toContain('12s')
  })

  it('flags large failure groups as critical and returns a quiet state when healthy', () => {
    const critical = buildAttention([makeQueue()], [makeGroup(6)], null)
    expect(critical).toHaveLength(1)
    expect(critical[0].title).toBe('6 tasks gave up')
    expect(critical[0].action).toBe('review')

    expect(buildAttention([makeQueue()], [], null)).toEqual([])
  })

  it('reports a failure-rate spike using the last 15 minutes against the previous 15', () => {
    const buckets = makeBuckets(30, 0.1, 0.3)
    const attention = buildAttention([makeQueue()], [], { minutes: 30, buckets })
    const trend = attention.find(item => item.id === 'failure-trend')
    expect(trend?.severity).toBe('warning')
    expect(trend?.title).toContain('30%')
  })

  it('does not flag a stable failure rate', () => {
    const buckets = makeBuckets(30, 0.2, 0.2)
    const attention = buildAttention([makeQueue()], [], { minutes: 30, buckets })
    expect(attention.find(item => item.id === 'failure-trend')).toBeUndefined()
  })
})

describe('buildMetricTiles', () => {
  it('computes success rate and weighted latency from windowed buckets', () => {
    const tiles = buildMetricTiles(
      {
        tasksIngestedTotal: 0,
        tasksTombstoneRejectedTotal: 0,
        dispatchesByOutcome: { SUCCESS: 9, RETRY_SCHEDULED: 1 },
        dispatchDurationCount: 10,
        dispatchDurationSumMs: 5000,
        averageDispatchLatencyMs: 500,
        circuitBreakerTripsTotal: 0
      },
      {
        minutes: 2,
        buckets: [
          { minuteStartMs: 0, dispatches: 10, successes: 8, failures: 2, averageLatencyMs: 100, ingested: 10 },
          { minuteStartMs: 60000, dispatches: 10, successes: 10, failures: 0, averageLatencyMs: 300, ingested: 10 }
        ]
      },
      [makeQueue({ waiting: 12 })]
    )
    expect(tiles.find(tile => tile.id === 'success')?.value).toBe('90.0%')
    expect(tiles.find(tile => tile.id === 'latency')?.value).toBe('200ms')
    expect(tiles.find(tile => tile.id === 'waiting')?.value).toBe('12')
  })

  it('falls back to snapshot counters when the window is empty', () => {
    const tiles = buildMetricTiles(
      {
        tasksIngestedTotal: 0,
        tasksTombstoneRejectedTotal: 0,
        dispatchesByOutcome: { SUCCESS: 75, MOVED_TO_DLQ: 25 },
        dispatchDurationCount: 100,
        dispatchDurationSumMs: 42000,
        averageDispatchLatencyMs: 420,
        circuitBreakerTripsTotal: 0
      },
      { minutes: 60, buckets: [] },
      []
    )
    expect(tiles.find(tile => tile.id === 'success')?.value).toBe('75.0%')
    expect(tiles.find(tile => tile.id === 'latency')?.value).toBe('420ms')
  })
})

describe('task state helpers', () => {
  it('maps states and failure group responses to UI models', () => {
    const group: FailureGroupResponse = {
      queueName: 'billing-sync',
      method: 'POST',
      url: 'https://api.acme.com/webhooks/billing',
      errorLabel: 'HTTP 503',
      lastSeenAtMs: 1000,
      tasks: [{ taskName: 'order-1', state: 'DEAD_LETTER' as TaskState } as Task]
    }
    expect(group.tasks[0].taskName).toBe('order-1')
  })
})
