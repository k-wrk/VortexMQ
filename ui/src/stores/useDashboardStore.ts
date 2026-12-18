import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import type {
  MetricsSnapshotResponse,
  MetricsTimeseriesResponse,
  QueueResponse
} from '../services/apiTypes'
import { fetchFailures, fetchMetrics, fetchQueues, fetchTimeseries } from '../services/dashboardService'
import {
  buildAttention,
  buildMetricTiles,
  toFailureGroupModel,
  toQueueSummary,
  type FailureGroupModel,
  type QueueSummary
} from '../utils/queueModel'
import { useAuthStore } from './useAuthStore'

export const useDashboardStore = defineStore('dashboard', () => {
  const auth = useAuthStore()
  const queueResponses = ref<QueueResponse[]>([])
  const metrics = ref<MetricsSnapshotResponse | null>(null)
  const timeseries = ref<MetricsTimeseriesResponse | null>(null)
  const failureGroups = ref<FailureGroupModel[]>([])
  const loading = ref(false)
  const initialized = ref(false)
  const lastError = ref<string | null>(null)

  let inFlight: Promise<void> | null = null
  let refreshTimer: number | null = null

  const queues = computed<QueueSummary[]>(() => queueResponses.value.map(toQueueSummary))
  const attention = computed(() => buildAttention(queues.value, failureGroups.value, timeseries.value))
  const metricTiles = computed(() => buildMetricTiles(metrics.value, timeseries.value, queues.value))
  const failedTotal = computed(() => failureGroups.value.reduce((sum, group) => sum + group.tasks.length, 0))
  const pausedQueues = computed(() => queues.value.filter(queue => queue.deliveriesPaused))
  const isHealthy = computed(() => attention.value.length === 0)

  const sortedQueues = computed(() => {
    const rank = (queue: QueueSummary) => {
      if (queue.deliveriesPaused) return 0
      if (!queue.running) return 1
      if (queue.failed > 0) return 2
      return 3
    }
    return [...queues.value].sort((a, b) => {
      const byRank = rank(a) - rank(b)
      if (byRank !== 0) return byRank
      if (b.failed !== a.failed) return b.failed - a.failed
      return a.name.localeCompare(b.name)
    })
  })

  function findQueue(name: string): QueueSummary | undefined {
    return queues.value.find(queue => queue.name === name)
  }

  async function refresh(): Promise<void> {
    if (!auth.canConnect) return
    if (inFlight) return inFlight
    loading.value = true
    inFlight = (async () => {
      try {
        const [queuesRes, metricsRes, timeseriesRes, failuresRes] = await Promise.all([
          fetchQueues(),
          fetchMetrics().catch(() => null),
          fetchTimeseries(60).catch(() => null),
          fetchFailures().catch(() => null)
        ])
        queueResponses.value = queuesRes
        if (metricsRes) metrics.value = metricsRes
        if (timeseriesRes) timeseries.value = timeseriesRes
        if (failuresRes) failureGroups.value = failuresRes.map(toFailureGroupModel)
        lastError.value = null
        initialized.value = true
      } catch (error) {
        const message = error instanceof Error ? error.message : String(error)
        if (!message.includes('401') && !message.includes('Authentication')) lastError.value = message
      } finally {
        loading.value = false
        inFlight = null
      }
    })()
    return inFlight
  }

  function scheduleRefresh(delayMs = 250) {
    if (refreshTimer !== null) return
    refreshTimer = window.setTimeout(() => {
      refreshTimer = null
      void refresh()
    }, delayMs)
  }

  function setFailureGroups(groups: FailureGroupModel[]) {
    failureGroups.value = groups
  }

  return {
    queueResponses,
    metrics,
    timeseries,
    failureGroups,
    loading,
    initialized,
    lastError,
    queues,
    sortedQueues,
    attention,
    metricTiles,
    failedTotal,
    pausedQueues,
    isHealthy,
    findQueue,
    refresh,
    scheduleRefresh,
    setFailureGroups
  }
})
