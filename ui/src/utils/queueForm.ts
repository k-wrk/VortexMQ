import type { BackoffStepPreview, CreateQueueRequest, Queue, UpdateQueueRequest } from '../services/apiTypes'
import { previewBackoff } from './queueModel'

export interface QueueFormValues {
  name: string
  maxDispatchesPerSecond: number
  maxBurstSize: number
  maxConcurrentDispatches: number
  maxAttempts: number
  minBackoffSeconds: number
  maxBackoffSeconds: number
  maxDoublings: number
  nonRetryableStatusCodes: string
  failureThreshold: number
  openDurationSeconds: number
  tombstoneProtectionSeconds: number
  hmacSecret: string
  bearerToken: string
  dlqWebhookUrl: string
}

function toNumber(value: unknown, fallback: number): number {
  const parsed = typeof value === 'number' ? value : parseFloat(String(value))
  return Number.isFinite(parsed) ? parsed : fallback
}

function toInteger(value: unknown, fallback: number): number {
  const parsed = Math.trunc(toNumber(value, fallback))
  return Number.isFinite(parsed) ? parsed : fallback
}

export function defaultQueueForm(): QueueFormValues {
  return {
    name: '',
    maxDispatchesPerSecond: 10,
    maxBurstSize: 10,
    maxConcurrentDispatches: 10,
    maxAttempts: 5,
    minBackoffSeconds: 1,
    maxBackoffSeconds: 300,
    maxDoublings: 4,
    nonRetryableStatusCodes: '',
    failureThreshold: 5,
    openDurationSeconds: 15,
    tombstoneProtectionSeconds: 3600,
    hmacSecret: '',
    bearerToken: '',
    dlqWebhookUrl: ''
  }
}

export function queueToForm(queue: Queue): QueueFormValues {
  return {
    name: queue.name,
    maxDispatchesPerSecond: queue.rateLimits.maxDispatchesPerSecond,
    maxBurstSize: queue.rateLimits.maxBurstSize,
    maxConcurrentDispatches: queue.rateLimits.maxConcurrentDispatches,
    maxAttempts: queue.retryConfig.maxAttempts,
    minBackoffSeconds: queue.retryConfig.minBackoffMs / 1000,
    maxBackoffSeconds: queue.retryConfig.maxBackoffMs / 1000,
    maxDoublings: queue.retryConfig.maxDoublings,
    nonRetryableStatusCodes: (queue.retryConfig.nonRetryableStatusCodes || []).join(', '),
    failureThreshold: queue.circuitBreakerConfig.failureThreshold,
    openDurationSeconds: queue.circuitBreakerConfig.openDurationMs / 1000,
    tombstoneProtectionSeconds: queue.tombstoneTtlMs / 1000,
    hmacSecret: queue.pushAuthConfig.hmacSecret || '',
    bearerToken: queue.pushAuthConfig.bearerToken || '',
    dlqWebhookUrl: queue.deadLetterConfig.webhookUrl || ''
  }
}

function parseNonRetryable(raw: string): number[] {
  return raw
    .split(',')
    .map(part => parseInt(part.trim(), 10))
    .filter(code => Number.isFinite(code) && code >= 100 && code <= 599)
}

function normalize(values: QueueFormValues) {
  const minBackoffMs = Math.round(toNumber(values.minBackoffSeconds, 1) * 1000)
  const maxBackoffMs = Math.max(minBackoffMs, Math.round(toNumber(values.maxBackoffSeconds, 300) * 1000))
  return {
    rateLimits: {
      maxDispatchesPerSecond: toNumber(values.maxDispatchesPerSecond, 10),
      maxBurstSize: Math.max(1, toInteger(values.maxBurstSize, 10)),
      maxConcurrentDispatches: Math.max(1, toInteger(values.maxConcurrentDispatches, 10))
    },
    retryConfig: {
      maxAttempts: toInteger(values.maxAttempts, 5),
      minBackoffMs,
      maxBackoffMs,
      maxDoublings: Math.max(0, toInteger(values.maxDoublings, 4)),
      nonRetryableStatusCodes: parseNonRetryable(values.nonRetryableStatusCodes || ''),
      respectRetryAfterHeader: true
    },
    circuitBreakerConfig: {
      enabled: true,
      failureThreshold: Math.max(1, toInteger(values.failureThreshold, 5)),
      openDurationMs: Math.max(500, Math.round(toNumber(values.openDurationSeconds, 15) * 1000))
    },
    pushAuthConfig: {
      hmacSecret: values.hmacSecret.trim() || null,
      bearerToken: values.bearerToken.trim() || null
    },
    deadLetterConfig: {
      webhookUrl: values.dlqWebhookUrl.trim() || null
    },
    tombstoneTtlMs: Math.max(0, Math.round(toNumber(values.tombstoneProtectionSeconds, 3600) * 1000))
  }
}

export function formToCreateRequest(values: QueueFormValues): CreateQueueRequest {
  return { name: values.name.trim(), ...normalize(values) }
}

export function formToUpdateRequest(values: QueueFormValues): UpdateQueueRequest {
  return normalize(values)
}

export function formBackoffPreview(values: QueueFormValues): BackoffStepPreview[] {
  return previewBackoff({
    minBackoffMs: toNumber(values.minBackoffSeconds, 1) * 1000,
    maxBackoffMs: Math.max(1, toNumber(values.maxBackoffSeconds, 300) * 1000),
    maxDoublings: Math.max(0, toInteger(values.maxDoublings, 4)),
    maxAttempts: toInteger(values.maxAttempts, 5)
  })
}
