import { apiFetch } from './apiClient'
import type {
  BulkOperationResponse,
  CreateQueueRequest,
  FailureGroupResponse,
  MetricsSnapshotResponse,
  MetricsTimeseriesResponse,
  QueueResponse,
  UpdateQueueRequest
} from './apiTypes'

export function fetchQueues(): Promise<QueueResponse[]> {
  return apiFetch<QueueResponse[]>('/api/v1/queues')
}

export function fetchQueue(name: string): Promise<QueueResponse> {
  return apiFetch<QueueResponse>(`/api/v1/queues/${encodeURIComponent(name)}`)
}

export function fetchMetrics(): Promise<MetricsSnapshotResponse> {
  return apiFetch<MetricsSnapshotResponse>('/api/v1/metrics')
}

export function fetchTimeseries(minutes = 60): Promise<MetricsTimeseriesResponse> {
  return apiFetch<MetricsTimeseriesResponse>(`/api/v1/metrics/timeseries?minutes=${minutes}`)
}

export function fetchFailures(): Promise<FailureGroupResponse[]> {
  return apiFetch<FailureGroupResponse[]>('/api/v1/failures')
}

export function createQueue(request: CreateQueueRequest): Promise<QueueResponse> {
  return apiFetch<QueueResponse>('/api/v1/queues', { method: 'POST', body: JSON.stringify(request) })
}

export function updateQueue(name: string, request: UpdateQueueRequest): Promise<QueueResponse> {
  return apiFetch<QueueResponse>(`/api/v1/queues/${encodeURIComponent(name)}`, {
    method: 'PATCH',
    body: JSON.stringify(request)
  })
}

export function deleteQueue(name: string): Promise<BulkOperationResponse> {
  return apiFetch<BulkOperationResponse>(`/api/v1/queues/${encodeURIComponent(name)}`, { method: 'DELETE' })
}

export type QueueAction = 'pause' | 'resume' | 'purge' | 'replay-dlq' | 'reset-circuit'

export function queueAction(name: string, action: QueueAction): Promise<QueueResponse | BulkOperationResponse> {
  return apiFetch<QueueResponse | BulkOperationResponse>(
    `/api/v1/queues/${encodeURIComponent(name)}/${action}`,
    { method: 'POST' }
  )
}

export function replayBatch(queueName: string, taskNames: string[]): Promise<BulkOperationResponse> {
  return apiFetch<BulkOperationResponse>(
    `/api/v1/queues/${encodeURIComponent(queueName)}/tasks/replay-batch`,
    { method: 'POST', body: JSON.stringify({ taskNames }) }
  )
}
