import { apiFetch } from './apiClient'
import type {
  BatchCreateTasksResponse,
  BulkOperationResponse,
  CreateTaskRequest,
  QueueTombstonesResponse,
  Task,
  TaskDetailResponse,
  TaskState
} from './apiTypes'

export function fetchTasks(queueName: string, state?: TaskState | ''): Promise<Task[]> {
  const query = state ? `?state=${encodeURIComponent(state)}` : ''
  return apiFetch<Task[]>(`/api/v1/queues/${encodeURIComponent(queueName)}/tasks${query}`)
}

export function fetchTaskDetail(queueName: string, taskName: string): Promise<TaskDetailResponse> {
  return apiFetch<TaskDetailResponse>(
    `/api/v1/queues/${encodeURIComponent(queueName)}/tasks/${encodeURIComponent(taskName)}`
  )
}

export function createTask(queueName: string, request: CreateTaskRequest): Promise<Task> {
  return apiFetch<Task>(`/api/v1/queues/${encodeURIComponent(queueName)}/tasks`, {
    method: 'POST',
    body: JSON.stringify(request)
  })
}

export function createTasksBatch(queueName: string, tasks: CreateTaskRequest[]): Promise<BatchCreateTasksResponse> {
  return apiFetch<BatchCreateTasksResponse>(
    `/api/v1/queues/${encodeURIComponent(queueName)}/tasks/batch`,
    { method: 'POST', body: JSON.stringify({ tasks }) }
  )
}

export function runTask(queueName: string, taskName: string): Promise<TaskDetailResponse> {
  return apiFetch<TaskDetailResponse>(
    `/api/v1/queues/${encodeURIComponent(queueName)}/tasks/${encodeURIComponent(taskName)}/run`,
    { method: 'POST' }
  )
}

export function replayTask(queueName: string, taskName: string): Promise<TaskDetailResponse> {
  return apiFetch<TaskDetailResponse>(
    `/api/v1/queues/${encodeURIComponent(queueName)}/tasks/${encodeURIComponent(taskName)}/replay`,
    { method: 'POST' }
  )
}

export function cancelTask(queueName: string, taskName: string): Promise<Task> {
  return apiFetch<Task>(
    `/api/v1/queues/${encodeURIComponent(queueName)}/tasks/${encodeURIComponent(taskName)}`,
    { method: 'DELETE' }
  )
}

export function fetchTombstones(queueName: string): Promise<QueueTombstonesResponse> {
  return apiFetch<QueueTombstonesResponse>(
    `/api/v1/queues/${encodeURIComponent(queueName)}/tombstones`
  )
}

export function replayAllFailed(queueName: string): Promise<BulkOperationResponse> {
  return apiFetch<BulkOperationResponse>(
    `/api/v1/queues/${encodeURIComponent(queueName)}/replay-dlq`,
    { method: 'POST' }
  )
}

export function purgeQueue(queueName: string): Promise<BulkOperationResponse> {
  return apiFetch<BulkOperationResponse>(
    `/api/v1/queues/${encodeURIComponent(queueName)}/purge`,
    { method: 'POST' }
  )
}
