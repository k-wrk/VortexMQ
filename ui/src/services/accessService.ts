import { apiFetch } from './apiClient'
import type { ApiKeyListResponse, CreatedApiKey, ManagedApiKey } from './apiTypes'

export function fetchApiKeys(): Promise<ApiKeyListResponse> {
  return apiFetch<ApiKeyListResponse>('/api/v1/api-keys')
}

export function createApiKey(name: string, scopes: string[]): Promise<CreatedApiKey> {
  return apiFetch<CreatedApiKey>('/api/v1/api-keys', {
    method: 'POST',
    body: JSON.stringify({ name, scopes })
  })
}

export function revokeApiKey(id: string): Promise<{ id: string; status: string }> {
  return apiFetch<{ id: string; status: string }>(`/api/v1/api-keys/${encodeURIComponent(id)}`, {
    method: 'DELETE'
  })
}

export type { ManagedApiKey }
