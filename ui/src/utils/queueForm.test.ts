import { describe, expect, it } from 'vitest'
import type { Queue } from '../services/apiTypes'
import {
  defaultQueueForm,
  formBackoffPreview,
  formToCreateRequest,
  formToUpdateRequest,
  queueToForm
} from './queueForm'

function makeQueue(overrides: Partial<Queue> = {}): Queue {
  return {
    name: 'payments-push',
    state: 'RUNNING',
    rateLimits: { maxDispatchesPerSecond: 10, maxBurstSize: 10, maxConcurrentDispatches: 5 },
    retryConfig: {
      maxAttempts: 5,
      minBackoffMs: 1000,
      maxBackoffMs: 300000,
      maxDoublings: 4,
      nonRetryableStatusCodes: [400, 422],
      respectRetryAfterHeader: true
    },
    circuitBreakerConfig: { enabled: true, failureThreshold: 5, openDurationMs: 15000 },
    pushAuthConfig: { hmacSecret: '***', bearerToken: null },
    deadLetterConfig: { webhookUrl: 'https://ops.example.com/dlq' },
    tombstoneTtlMs: 3600000,
    createdAtMs: 0,
    updatedAtMs: 0,
    ...overrides
  }
}

describe('queueForm', () => {
  it('converts default form values into a create request with milliseconds', () => {
    const values = { ...defaultQueueForm(), name: 'orders' }
    const request = formToCreateRequest(values)
    expect(request.name).toBe('orders')
    expect(request.rateLimits.maxConcurrentDispatches).toBe(10)
    expect(request.retryConfig.minBackoffMs).toBe(1000)
    expect(request.retryConfig.maxBackoffMs).toBe(300000)
    expect(request.circuitBreakerConfig.openDurationMs).toBe(15000)
    expect(request.tombstoneTtlMs).toBe(3600000)
    expect(request.pushAuthConfig.hmacSecret).toBeNull()
    expect(request.retryConfig.nonRetryableStatusCodes).toEqual([])
  })

  it('maps an existing queue to form values and back without losing configuration', () => {
    const queue = makeQueue()
    const values = queueToForm(queue)
    expect(values.minBackoffSeconds).toBe(1)
    expect(values.maxBackoffSeconds).toBe(300)
    expect(values.openDurationSeconds).toBe(15)
    expect(values.tombstoneProtectionSeconds).toBe(3600)
    expect(values.nonRetryableStatusCodes).toBe('400, 422')
    expect(values.hmacSecret).toBe('***')

    const update = formToUpdateRequest(values)
    expect(update.rateLimits.maxConcurrentDispatches).toBe(5)
    expect(update.retryConfig.nonRetryableStatusCodes).toEqual([400, 422])
    expect(update.retryConfig.minBackoffMs).toBe(1000)
    expect(update.retryConfig.maxBackoffMs).toBe(300000)
    expect(update.pushAuthConfig.hmacSecret).toBe('***')
    expect(update.deadLetterConfig.webhookUrl).toBe('https://ops.example.com/dlq')
  })

  it('ignores invalid status codes and clamps delays', () => {
    const values = {
      ...defaultQueueForm(),
      nonRetryableStatusCodes: '400, abc, 99, 500',
      minBackoffSeconds: 10,
      maxBackoffSeconds: 2
    }
    const update = formToUpdateRequest(values)
    expect(update.retryConfig.nonRetryableStatusCodes).toEqual([400, 500])
    expect(update.retryConfig.minBackoffMs).toBe(10000)
    expect(update.retryConfig.maxBackoffMs).toBe(10000)
  })

  it('derives a backoff preview from the form values', () => {
    const values = { ...defaultQueueForm(), minBackoffSeconds: 1, maxBackoffSeconds: 30, maxDoublings: 1, maxAttempts: 4 }
    const preview = formBackoffPreview(values)
    expect(preview.map(step => step.baseDelayMs)).toEqual([1000, 2000, 4000])
  })
})
