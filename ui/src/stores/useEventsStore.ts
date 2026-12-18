import { defineStore } from 'pinia'
import { ref } from 'vue'
import type { TaskAttempt, VortexRealtimeEvent } from '../services/apiTypes'
import { fetchRecentAttempts } from '../services/systemService'
import { toActivityItem, toAttemptActivity, type ActivityItem } from '../utils/queueModel'

export const useEventsStore = defineStore('events', () => {
  const events = ref<ActivityItem[]>([])
  const connected = ref(false)
  let initialLoaded = false

  function pushEvent(event: VortexRealtimeEvent) {
    events.value.unshift(toActivityItem(event))
    if (events.value.length > 80) events.value.splice(80)
  }

  async function loadInitial(force = false) {
    if (initialLoaded && !force) return
    try {
      const attempts: TaskAttempt[] = await fetchRecentAttempts(30)
      const mapped = attempts.map(toAttemptActivity).sort((a, b) => b.atMs - a.atMs)
      const known = new Set(events.value.map(item => item.id))
      events.value = [...events.value, ...mapped.filter(item => !known.has(item.id))]
        .sort((a, b) => b.atMs - a.atMs)
        .slice(0, 80)
      initialLoaded = true
    } catch {
      // initial history is optional
    }
  }

  function setConnected(value: boolean) {
    connected.value = value
  }

  function clear() {
    events.value = []
  }

  function reset() {
    events.value = []
    connected.value = false
    initialLoaded = false
  }

  return { events, connected, pushEvent, loadInitial, setConnected, clear, reset }
})
