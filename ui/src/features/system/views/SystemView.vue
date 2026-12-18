<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useAuthStore } from '../../../stores/useAuthStore'
import { useDashboardStore } from '../../../stores/useDashboardStore'
import { useToastStore } from '../../../stores/useToastStore'
import { clearMockWorkerLogs, fetchMockWorkerLogs, fetchPrometheusText } from '../../../services/systemService'
import { createTask, createTasksBatch } from '../../../services/taskService'
import type { CreateTaskRequest, MockWorkerLogEntry } from '../../../services/apiTypes'
import { formatClock } from '../../../utils/format'
import { hmacLabel } from '../../../utils/queueModel'
import StatusBadge from '../../../components/StatusBadge.vue'

const auth = useAuthStore()
const dashboard = useDashboardStore()
const toast = useToastStore()

const prometheusText = ref('')
const workerLogs = ref<MockWorkerLogEntry[]>([])
const loading = ref(false)
const chaosQueue = ref('')
let timer: number | null = null

const queueNames = computed(() => dashboard.queues.map(queue => queue.name).sort((a, b) => a.localeCompare(b)))

watch(
  () => queueNames.value.join(','),
  () => {
    if (!chaosQueue.value || !queueNames.value.includes(chaosQueue.value)) {
      chaosQueue.value = queueNames.value[0] || ''
    }
  },
  { immediate: true }
)

async function load(showLoading = false) {
  if (!auth.canConnect) return
  if (showLoading) loading.value = true
  try {
    prometheusText.value = await fetchPrometheusText().catch(() => 'No metrics available.')
    if (auth.demoMode) {
      workerLogs.value = await fetchMockWorkerLogs().catch(() => [])
    }
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  void load(true)
  timer = window.setInterval(() => {
    if (document.visibilityState === 'visible') void load()
  }, 3000)
})

onBeforeUnmount(() => {
  if (timer !== null) window.clearInterval(timer)
})

async function copyMetrics() {
  await navigator.clipboard.writeText(prometheusText.value || '').catch(() => undefined)
  toast.success('Prometheus /metrics copied.')
}

async function clearLogs() {
  try {
    await clearMockWorkerLogs()
    toast.success('Mock worker deliveries cleared.')
    await load()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

function batchPayload(url: string, body: unknown): CreateTaskRequest {
  return {
    name: null,
    priority: 0,
    delaySeconds: null,
    dispatchDeadlineMs: 30000,
    httpRequest: { method: 'POST', url, headers: {}, body: JSON.stringify(body) }
  }
}

async function runScenario(scenario: string) {
  const queue = chaosQueue.value
  if (!queue) {
    toast.error('Create a queue first.')
    return
  }
  const base = `${window.location.origin}/api/v1/mock-worker`
  try {
    if (scenario === 'burst') {
      const tasks = Array.from({ length: 10 }, (_, i) => batchPayload(`${base}?status=200&delayMs=120`, { burstIndex: i + 1 }))
      await createTasksBatch(queue, tasks)
    } else if (scenario === 'retry-recover') {
      await createTask(queue, {
        name: null,
        priority: 0,
        delaySeconds: null,
        dispatchDeadlineMs: 30000,
        httpRequest: {
          method: 'POST',
          url: `${base}?status=200&failTimes=2`,
          headers: {},
          body: '{"scenario":"retry-recover"}'
        }
      })
    } else if (scenario === 'retry-after') {
      await createTask(queue, {
        name: null,
        priority: 0,
        delaySeconds: null,
        dispatchDeadlineMs: 30000,
        httpRequest: {
          method: 'POST',
          url: `${base}?status=429&failTimes=1&retryAfterSeconds=4`,
          headers: {},
          body: '{"scenario":"retry-after"}'
        }
      })
    } else if (scenario === 'trip-cb') {
      const tasks = Array.from({ length: 5 }, (_, i) => batchPayload(`${base}?status=500`, { trip: i + 1 }))
      await createTasksBatch(queue, tasks)
    }
    toast.success(`Demo scenario sent to ${queue}.`)
    await dashboard.refresh()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}
</script>

<template>
  <div class="flex flex-col gap-4">
    <div v-if="auth.demoMode" class="card bg-base-100 border border-base-300">
      <div class="card-body gap-4">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h2 class="card-title text-sm">Demo scenarios</h2>
            <p class="text-xs text-base-content/60">
              Available in dev/demo mode — triggers scenarios against the built-in mock worker.
            </p>
          </div>
          <select v-model="chaosQueue" class="select select-sm font-mono w-56" aria-label="Target queue for demo scenario">
            <option v-for="name in queueNames" :key="name" :value="name">{{ name }}</option>
          </select>
        </div>
        <div class="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-4 gap-3">
          <div class="card bg-base-200/70 border border-base-300">
            <div class="card-body p-4 justify-between gap-3">
              <div>
                <h3 class="font-semibold text-xs">1. Healthy burst (10 tasks)</h3>
                <p class="text-xs text-base-content/60 mt-1">Tests the rate limit and max concurrency at once.</p>
              </div>
              <button class="btn btn-outline btn-xs w-fit" type="button" @click="runScenario('burst')">Run burst</button>
            </div>
          </div>
          <div class="card bg-base-200/70 border border-base-300">
            <div class="card-body p-4 justify-between gap-3">
              <div>
                <h3 class="font-semibold text-xs">2. Transient failure → recovery</h3>
                <p class="text-xs text-base-content/60 mt-1">Worker fails twice with HTTP 503, then succeeds on attempt 3.</p>
              </div>
              <button class="btn btn-outline btn-xs w-fit" type="button" @click="runScenario('retry-recover')">Run retry</button>
            </div>
          </div>
          <div class="card bg-base-200/70 border border-base-300">
            <div class="card-body p-4 justify-between gap-3">
              <div>
                <h3 class="font-semibold text-xs">3. Retry-After (429)</h3>
                <p class="text-xs text-base-content/60 mt-1">Worker responds HTTP 429 with Retry-After: 4s.</p>
              </div>
              <button class="btn btn-outline btn-xs w-fit" type="button" @click="runScenario('retry-after')">Run 429</button>
            </div>
          </div>
          <div class="card bg-base-200/70 border border-base-300">
            <div class="card-body p-4 justify-between gap-3">
              <div>
                <h3 class="font-semibold text-xs">4. Pause deliveries and fail</h3>
                <p class="text-xs text-base-content/60 mt-1">Sends failing HTTP 500 tasks to trip the circuit breaker.</p>
              </div>
              <button class="btn btn-soft btn-error btn-xs w-fit" type="button" @click="runScenario('trip-cb')">Trip breaker</button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <div v-if="auth.demoMode" class="card bg-base-100 border border-base-300">
      <div class="card-body p-0">
        <div class="flex items-center justify-between px-4 py-3 border-b border-base-300">
          <div>
            <h2 class="font-semibold text-sm">Mock worker deliveries</h2>
            <p class="text-xs text-base-content/60">Recent deliveries received by /api/v1/mock-worker</p>
          </div>
          <button class="btn btn-ghost btn-xs" type="button" @click="clearLogs">Clear logs</button>
        </div>
        <div class="overflow-x-auto">
          <table class="table table-sm">
            <thead>
              <tr>
                <th>Time</th>
                <th>Type</th>
                <th>Status</th>
                <th>Signature</th>
                <th>Trace ID</th>
                <th>Note</th>
              </tr>
            </thead>
            <tbody>
              <tr v-if="!workerLogs.length">
                <td colspan="6" class="text-center py-8 text-base-content/50">No mock worker deliveries recorded yet.</td>
              </tr>
              <tr v-for="log in workerLogs.slice(0, 25)" :key="log.id">
                <td class="font-mono text-base-content/60 whitespace-nowrap">{{ formatClock(log.timestampMs) }}</td>
                <td class="font-mono whitespace-nowrap">{{ log.type }}</td>
                <td class="whitespace-nowrap">
                  <StatusBadge
                    :label="String(log.responseStatus)"
                    :tone="log.responseStatus >= 200 && log.responseStatus < 300 ? 'good' : 'critical'"
                  />
                </td>
                <td class="whitespace-nowrap">
                  <StatusBadge
                    :label="hmacLabel(log.hmacStatus)"
                    :tone="log.hmacStatus === 'VERIFIED' || log.hmacStatus === 'SIGNED' ? 'good' : log.hmacStatus === 'INVALID' ? 'critical' : 'neutral'"
                  />
                </td>
                <td class="font-mono truncate-cell">{{ log.traceparent || '—' }}</td>
                <td class="text-base-content/70">{{ log.note }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>

    <div class="card bg-base-100 border border-base-300">
      <div class="card-body gap-3">
        <div class="flex items-center justify-between">
          <div>
            <h2 class="card-title text-sm">Prometheus metrics (/metrics)</h2>
            <p class="text-xs text-base-content/60">Native Prometheus text exposition format (0.0.4)</p>
          </div>
          <button class="btn btn-outline btn-xs" type="button" @click="copyMetrics">Copy /metrics</button>
        </div>
        <pre class="bg-base-200 border border-base-300 rounded-box p-3 text-xs font-mono max-h-96 overflow-auto">{{ prometheusText || (loading ? 'Loading metrics…' : 'No metrics available.') }}</pre>
      </div>
    </div>
  </div>
</template>
