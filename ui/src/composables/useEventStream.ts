import { onBeforeUnmount, watch } from 'vue'
import type { VortexRealtimeEvent } from '../services/apiTypes'
import { getStoredApiKey } from '../services/apiClient'
import { useAuthStore } from '../stores/useAuthStore'
import { useDashboardStore } from '../stores/useDashboardStore'
import { useEventsStore } from '../stores/useEventsStore'

export function useEventStream() {
  const auth = useAuthStore()
  const dashboard = useDashboardStore()
  const events = useEventsStore()

  let controller: AbortController | null = null
  let retryTimer: number | null = null
  let active = false

  function handleBlock(block: string) {
    const dataLines = block
      .split('\n')
      .filter(line => line.startsWith('data:'))
      .map(line => line.slice(5).trim())
    if (!dataLines.length) return
    try {
      const parsed = JSON.parse(dataLines.join('\n'))
      if (parsed && typeof parsed.type === 'string') {
        events.pushEvent(parsed as VortexRealtimeEvent)
        dashboard.scheduleRefresh()
      }
    } catch {
      // ignore malformed frames
    }
  }

  async function connect() {
    if (!active) return
    controller = new AbortController()
    const headers: Record<string, string> = {}
    const key = getStoredApiKey()
    if (key) headers['X-API-Key'] = key
    try {
      const response = await fetch('/api/v1/events/stream', {
        credentials: 'same-origin',
        headers,
        signal: controller.signal
      })
      if (!response.ok || !response.body) throw new Error(`HTTP ${response.status}`)
      events.setConnected(true)
      const reader = response.body.getReader()
      const decoder = new TextDecoder()
      let buffer = ''
      while (active) {
        const { done, value } = await reader.read()
        if (done) break
        buffer += decoder.decode(value, { stream: true })
        let boundary = buffer.indexOf('\n\n')
        while (boundary >= 0) {
          const block = buffer.slice(0, boundary)
          buffer = buffer.slice(boundary + 2)
          handleBlock(block)
          boundary = buffer.indexOf('\n\n')
        }
      }
    } catch {
      events.setConnected(false)
    }
    if (active) retryTimer = window.setTimeout(connect, 2000)
  }

  function stop() {
    active = false
    if (retryTimer !== null) {
      window.clearTimeout(retryTimer)
      retryTimer = null
    }
    controller?.abort()
    controller = null
    events.setConnected(false)
  }

  function start() {
    if (active) return
    active = true
    void events.loadInitial()
    void connect()
  }

  watch(
    () => auth.canConnect,
    canConnect => {
      if (canConnect) start()
      else stop()
    },
    { immediate: true }
  )

  onBeforeUnmount(stop)

  return { stop }
}
