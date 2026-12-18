import { apiFetch, apiText } from './apiClient'
import type { MockWorkerLogEntry, TaskAttempt } from './apiTypes'

export function fetchPrometheusText(): Promise<string> {
  return apiText('/metrics')
}

export function fetchMockWorkerLogs(): Promise<MockWorkerLogEntry[]> {
  return apiFetch<MockWorkerLogEntry[]>('/api/v1/mock-worker/logs')
}

export function clearMockWorkerLogs(): Promise<unknown> {
  return apiFetch('/api/v1/mock-worker/logs', { method: 'DELETE' })
}

export function fetchRecentAttempts(limit = 35): Promise<TaskAttempt[]> {
  return apiFetch<TaskAttempt[]>(`/api/v1/attempts/recent?limit=${limit}`)
}
