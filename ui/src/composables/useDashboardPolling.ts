import { onBeforeUnmount, watch } from 'vue'
import { useAuthStore } from '../stores/useAuthStore'
import { useDashboardStore } from '../stores/useDashboardStore'

export function useDashboardPolling(intervalMs = 2000) {
  const auth = useAuthStore()
  const dashboard = useDashboardStore()
  let timer: number | null = null

  function tick() {
    if (auth.canConnect) void dashboard.refresh()
  }

  function start() {
    tick()
    timer = window.setInterval(tick, intervalMs)
  }

  function stop() {
    if (timer !== null) {
      window.clearInterval(timer)
      timer = null
    }
  }

  watch(
    () => auth.canConnect,
    canConnect => {
      if (canConnect) {
        start()
      } else {
        stop()
      }
    },
    { immediate: true }
  )

  onBeforeUnmount(stop)

  return { stop }
}
