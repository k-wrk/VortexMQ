import { apiFetch } from './apiClient'
import type {
  CreateScheduleRequest,
  Schedule,
  ScheduleState,
  TriggerScheduleResponse,
  UpdateScheduleRequest
} from './apiTypes'

export function fetchSchedules(): Promise<Schedule[]> {
  return apiFetch<Schedule[]>('/api/v1/schedules')
}

export function createSchedule(request: CreateScheduleRequest): Promise<Schedule> {
  return apiFetch<Schedule>('/api/v1/schedules', { method: 'POST', body: JSON.stringify(request) })
}

export function updateSchedule(name: string, request: UpdateScheduleRequest): Promise<Schedule> {
  return apiFetch<Schedule>(`/api/v1/schedules/${encodeURIComponent(name)}`, {
    method: 'PATCH',
    body: JSON.stringify(request)
  })
}

export function deleteSchedule(name: string): Promise<{ name: string; status: string }> {
  return apiFetch<{ name: string; status: string }>(`/api/v1/schedules/${encodeURIComponent(name)}`, {
    method: 'DELETE'
  })
}

export function triggerSchedule(name: string): Promise<TriggerScheduleResponse> {
  return apiFetch<TriggerScheduleResponse>(`/api/v1/schedules/${encodeURIComponent(name)}:trigger`, {
    method: 'POST'
  })
}

export function setScheduleState(name: string, state: ScheduleState): Promise<Schedule> {
  return updateSchedule(name, { state })
}
