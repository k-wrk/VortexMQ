export class ApiError extends Error {
  constructor(public status: number, message: string, public code?: string) {
    super(message)
    this.name = 'ApiError'
  }
}

export interface ApiErrorBody {
  error?: string
  code?: number
  message?: string
}

let unauthorizedHandler: (() => void) | null = null

export function setUnauthorizedHandler(handler: () => void) {
  unauthorizedHandler = handler
}

export function getStoredApiKey(): string {
  return sessionStorage.getItem('vortexmq-api-key') || ''
}

export function setStoredApiKey(key: string) {
  if (key) sessionStorage.setItem('vortexmq-api-key', key)
  else sessionStorage.removeItem('vortexmq-api-key')
}

function buildHeaders(options: RequestInit): Record<string, string> {
  const headers: Record<string, string> = { ...(options.headers as Record<string, string> || {}) }
  const key = getStoredApiKey()
  if (key) headers['X-API-Key'] = key
  if (options.body && !headers['Content-Type']) headers['Content-Type'] = 'application/json'
  return headers
}

async function parseBody(response: Response): Promise<unknown> {
  const text = await response.text()
  if (!text) return null
  try {
    return JSON.parse(text)
  } catch {
    return text
  }
}

function toApiError(status: number, body: unknown): ApiError {
  if (body && typeof body === 'object' && 'message' in body) {
    const parsed = body as ApiErrorBody
    return new ApiError(status, parsed.message || `HTTP ${status}`, parsed.error)
  }
  return new ApiError(status, `HTTP ${status}`)
}

export async function apiFetch<T>(path: string, options: RequestInit = {}): Promise<T> {
  const response = await fetch(path, {
    credentials: 'same-origin',
    ...options,
    headers: buildHeaders(options)
  })
  if (response.status === 401) {
    setStoredApiKey('')
    unauthorizedHandler?.()
    throw new ApiError(401, 'Authentication required.')
  }
  const body = await parseBody(response)
  if (!response.ok) throw toApiError(response.status, body)
  return body as T
}

export async function apiText(path: string, options: RequestInit = {}): Promise<string> {
  const response = await fetch(path, {
    credentials: 'same-origin',
    ...options,
    headers: buildHeaders(options)
  })
  if (response.status === 401) {
    setStoredApiKey('')
    unauthorizedHandler?.()
    throw new ApiError(401, 'Authentication required.')
  }
  const text = await response.text()
  if (!response.ok) throw new ApiError(response.status, text || `HTTP ${response.status}`)
  return text
}

export async function rawFetch(path: string, options: RequestInit = {}): Promise<Response> {
  return fetch(path, { credentials: 'same-origin', ...options })
}
