import { apiFetch, rawFetch, ApiError, getStoredApiKey, setStoredApiKey } from './apiClient'
import type { AuthMeResponse, AuthStatusResponse } from './apiTypes'

export async function fetchAuthStatus(): Promise<AuthStatusResponse> {
  return apiFetch<AuthStatusResponse>('/api/v1/auth/status')
}

export async function fetchAuthMe(): Promise<AuthMeResponse> {
  return apiFetch<AuthMeResponse>('/api/v1/auth/me')
}

export async function loginWithPassword(email: string, password: string): Promise<AuthMeResponse> {
  const response = await rawFetch('/api/v1/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email, password })
  })
  if (!response.ok) {
    let message = 'Invalid email or password.'
    try {
      const body = await response.json()
      if (body?.message) message = body.message
    } catch {
      // keep default message
    }
    throw new ApiError(response.status, message)
  }
  return response.json()
}

export async function validateApiKey(key: string): Promise<AuthMeResponse> {
  setStoredApiKey(key)
  const me = await apiFetch<AuthMeResponse>('/api/v1/auth/me')
  if (!me.authenticated) {
    setStoredApiKey('')
    throw new ApiError(401, 'Invalid API key.')
  }
  return me
}

export async function logoutSession(): Promise<void> {
  await rawFetch('/api/v1/auth/logout', { method: 'POST' })
}

export { getStoredApiKey, setStoredApiKey }
