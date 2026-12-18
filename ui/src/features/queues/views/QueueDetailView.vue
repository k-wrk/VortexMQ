<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useDashboardStore } from '../../../stores/useDashboardStore'
import { useToastStore } from '../../../stores/useToastStore'
import { deleteQueue, queueAction, replayBatch } from '../../../services/dashboardService'
import { cancelTask, fetchTaskDetail, fetchTasks, replayTask, runTask } from '../../../services/taskService'
import type { Task, TaskDetailResponse } from '../../../services/apiTypes'
import QueueFormModal from '../components/QueueFormModal.vue'
import TaskTable from '../../tasks/components/TaskTable.vue'
import TaskInspectorDrawer from '../../tasks/components/TaskInspectorDrawer.vue'
import FailureGroupCard from '../../failures/components/FailureGroupCard.vue'
import ConfirmDialog from '../../../components/ConfirmDialog.vue'
import StatusBadge from '../../../components/StatusBadge.vue'
import UsageBar from '../../../components/UsageBar.vue'
import { formatDuration } from '../../../utils/format'
import { circuitLabel } from '../../../utils/queueModel'

type Tab = 'overview' | 'tasks' | 'failures' | 'settings'

type ConfirmState =
  | { kind: 'delete' }
  | { kind: 'cancel-task'; taskName: string }
  | { kind: 'retry-group'; groupId: string }
  | null

const route = useRoute()
const router = useRouter()
const dashboard = useDashboardStore()
const toast = useToastStore()

const queueName = computed(() => String(route.params.name ?? ''))
const queue = computed(() => dashboard.findQueue(queueName.value))
const activeTab = ref<Tab>('overview')

const editOpen = ref(false)
const confirmState = ref<ConfirmState>(null)
const tasks = ref<Task[]>([])
const tasksLoading = ref(false)
const drawerOpen = ref(false)
const selectedDetail = ref<TaskDetailResponse | null>(null)

let tasksTimer: number | null = null

const tabs: { id: Tab; label: string }[] = [
  { id: 'overview', label: 'Overview' },
  { id: 'tasks', label: 'Tasks' },
  { id: 'failures', label: 'Failures' },
  { id: 'settings', label: 'Settings' }
]

const queueFailures = computed(() =>
  dashboard.failureGroups.filter(group => group.queue === queueName.value)
)

const maxAttempts = computed(() => queue.value?.raw.queue.retryConfig.maxAttempts)

const confirmMeta = computed(() => {
  const state = confirmState.value
  if (!state) return { title: '', description: '', confirmLabel: '', tone: 'primary' as 'primary' | 'danger' }
  if (state.kind === 'delete') {
    return {
      title: `Delete queue ${queueName.value}?`,
      description: 'This permanently removes the queue and its stored tasks and schedules. This cannot be undone.',
      confirmLabel: 'Delete queue',
      tone: 'danger' as const
    }
  }
  if (state.kind === 'cancel-task') {
    return {
      title: `Cancel task ${state.taskName}?`,
      description: 'The task will not be delivered. Its task ID stays protected from duplicates until the duplicate-protection window expires.',
      confirmLabel: 'Cancel task',
      tone: 'danger' as const
    }
  }
  const group = dashboard.failureGroups.find(item => item.id === state.groupId)
  return {
    title: `Retry ${group?.tasks.length ?? 0} failed tasks?`,
    description: group
      ? `This sends ${group.tasks.length} requests to ${group.url} again. If it still returns ${group.errorLabel}, all of them will fail again.`
      : 'This sends the failed tasks again.',
    confirmLabel: 'Retry now',
    tone: 'primary' as const
  }
})

async function loadTasks(showLoading = false) {
  if (!queueName.value) return
  if (showLoading) tasksLoading.value = true
  try {
    tasks.value = await fetchTasks(queueName.value)
  } catch (error) {
    if (showLoading) toast.error(error instanceof Error ? error.message : String(error))
  } finally {
    tasksLoading.value = false
  }
}

onMounted(() => {
  if (activeTab.value === 'tasks') void loadTasks(true)
  tasksTimer = window.setInterval(() => {
    if (activeTab.value === 'tasks') void loadTasks()
  }, 2500)
})

onBeforeUnmount(() => {
  if (tasksTimer !== null) window.clearInterval(tasksTimer)
})

watch(activeTab, tab => {
  if (tab === 'tasks') void loadTasks(true)
})

watch(queueName, () => {
  tasks.value = []
  selectedDetail.value = null
  drawerOpen.value = false
  confirmState.value = null
  if (activeTab.value === 'tasks') void loadTasks(true)
})

async function togglePause() {
  if (!queue.value) return
  try {
    await queueAction(queue.value.name, queue.value.running ? 'pause' : 'resume')
    toast.success(queue.value.running ? `Queue ${queue.value.name} paused.` : `Queue ${queue.value.name} resumed.`)
    await dashboard.refresh()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

async function resumeDeliveries() {
  if (!queue.value) return
  try {
    await queueAction(queue.value.name, 'reset-circuit')
    toast.success(`Deliveries resumed for ${queue.value.name}.`)
    await dashboard.refresh()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

async function inspectTask(taskName: string) {
  try {
    selectedDetail.value = await fetchTaskDetail(queueName.value, taskName)
    drawerOpen.value = true
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

async function runTaskAction(taskName: string) {
  try {
    await runTask(queueName.value, taskName)
    toast.success(`Task ${taskName} will run now.`)
    await Promise.all([loadTasks(), dashboard.refresh()])
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

async function replayTaskAction(taskName: string) {
  try {
    await replayTask(queueName.value, taskName)
    toast.success(`Task ${taskName} queued again.`)
    await Promise.all([loadTasks(), dashboard.refresh()])
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

async function executeConfirm() {
  const state = confirmState.value
  if (!state) return
  try {
    if (state.kind === 'delete') {
      await deleteQueue(queueName.value)
      toast.success(`Queue ${queueName.value} deleted.`)
      confirmState.value = null
      await dashboard.refresh()
      await router.push('/queues')
      return
    }
    if (state.kind === 'cancel-task') {
      await cancelTask(queueName.value, state.taskName)
      toast.success(`Task ${state.taskName} canceled.`)
    } else if (state.kind === 'retry-group') {
      const group = dashboard.failureGroups.find(item => item.id === state.groupId)
      if (group) {
        const res = await replayBatch(group.queue, group.taskNames)
        toast.success(`${res.affectedCount} tasks queued again for retry.`)
      }
    }
    confirmState.value = null
    await Promise.all([loadTasks(), dashboard.refresh()])
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

function goToTasksScreen() {
  router.push({ path: '/tasks', query: { queue: queueName.value } })
}

function formatSecondsFromMs(ms: number): string {
  return formatDuration(ms)
}
</script>

<template>
  <div class="flex flex-col gap-4">
    <div class="flex flex-wrap items-center gap-2">
      <button class="btn btn-ghost btn-sm" type="button" @click="router.push('/queues')">← Queues</button>
      <template v-if="queue">
        <h2 class="font-mono font-bold text-base">{{ queue.name }}</h2>
        <StatusBadge :label="queue.running ? 'Running' : 'Paused'" :tone="queue.running ? 'good' : 'warning'" />
        <StatusBadge
          v-if="queue.circuitState !== 'CLOSED'"
          :label="circuitLabel(queue.circuitState)"
          :tone="queue.circuitState === 'OPEN' ? 'critical' : 'warning'"
        />
      </template>
    </div>

    <div v-if="!queue && dashboard.initialized" class="card bg-base-100 border border-base-300">
      <div class="card-body items-center text-center py-10 gap-3">
        <p class="text-sm text-base-content/70">Queue "{{ queueName }}" was not found.</p>
        <button class="btn btn-outline btn-sm" type="button" @click="router.push('/queues')">Back to Queues</button>
      </div>
    </div>

    <template v-else-if="queue">
      <div class="grid grid-cols-2 md:grid-cols-5 gap-3">
        <div class="card bg-base-100 border border-base-300">
          <div class="card-body p-3 gap-1">
            <div class="text-[10px] text-base-content/60">Waiting</div>
            <div class="font-mono font-bold text-lg">{{ queue.waiting }}</div>
          </div>
        </div>
        <div class="card bg-base-100 border border-base-300">
          <div class="card-body p-3 gap-1">
            <div class="text-[10px] text-base-content/60">In progress</div>
            <UsageBar :value="queue.inProgress" :max="queue.maxConcurrent" />
          </div>
        </div>
        <div class="card bg-base-100 border border-base-300">
          <div class="card-body p-3 gap-1">
            <div class="text-[10px] text-base-content/60">Succeeded</div>
            <div class="font-mono font-bold text-lg">{{ queue.succeeded }}</div>
          </div>
        </div>
        <div class="card bg-base-100 border border-base-300">
          <div class="card-body p-3 gap-1">
            <div class="text-[10px] text-base-content/60">Failed</div>
            <div class="font-mono font-bold text-lg">{{ queue.failed }}</div>
          </div>
        </div>
        <div class="card bg-base-100 border border-base-300">
          <div class="card-body p-3 gap-1">
            <div class="text-[10px] text-base-content/60">Protected task IDs</div>
            <div class="font-mono font-bold text-lg">{{ queue.raw.activeTombstonesCount }}</div>
          </div>
        </div>
      </div>

      <div class="flex flex-wrap items-center gap-2">
        <button class="btn btn-outline btn-sm" type="button" @click="togglePause">
          {{ queue.running ? 'Pause queue' : 'Resume queue' }}
        </button>
        <button
          v-if="queue.circuitState !== 'CLOSED'"
          class="btn btn-outline btn-sm"
          type="button"
          @click="resumeDeliveries"
        >
          Resume deliveries
        </button>
        <button class="btn btn-outline btn-sm" type="button" @click="editOpen = true">Edit queue</button>
        <button class="btn btn-soft btn-error btn-sm ml-auto" type="button" @click="confirmState = { kind: 'delete' }">
          Delete queue
        </button>
      </div>

      <div role="tablist" class="tabs tabs-border border-b border-base-300">
        <button
          v-for="tab in tabs"
          :key="tab.id"
          role="tab"
          class="tab tab-sm"
          :class="{ 'tab-active': activeTab === tab.id }"
          type="button"
          @click="activeTab = tab.id"
        >
          {{ tab.label }}
        </button>
      </div>

      <div v-if="activeTab === 'overview'" class="card bg-base-100 border border-base-300">
        <div class="card-body gap-3">
          <h3 class="font-semibold text-sm">How this queue behaves</h3>
          <div class="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-3 text-xs">
            <div>
              <div class="text-base-content/50">Rate limit</div>
              <div class="font-mono font-semibold">{{ queue.rateLimitPerSecond }} requests / sec</div>
            </div>
            <div>
              <div class="text-base-content/50">Burst allowance</div>
              <div class="font-mono font-semibold">{{ queue.raw.queue.rateLimits.maxBurstSize }}</div>
            </div>
            <div>
              <div class="text-base-content/50">Max concurrent requests</div>
              <div class="font-mono font-semibold">{{ queue.maxConcurrent }}</div>
            </div>
            <div>
              <div class="text-base-content/50">Max attempts</div>
              <div class="font-mono font-semibold">{{ maxAttempts === -1 ? 'Unlimited' : maxAttempts }}</div>
            </div>
          </div>
          <div class="bg-base-200 border border-base-300 rounded-box p-3">
            <p class="text-xs font-semibold mb-1.5">Retry schedule</p>
            <div
              v-if="queue.raw.backoffSchedulePreview.length"
              class="flex flex-wrap gap-x-4 gap-y-1 font-mono text-[11px] text-base-content/70"
            >
              <span v-for="step in queue.raw.backoffSchedulePreview" :key="step.retryIndex">
                attempt {{ step.attemptNumber }} → +{{ formatDuration(step.baseDelayMs) }}
                <span class="text-base-content/40">({{ step.phase.toLowerCase() }})</span>
              </span>
            </div>
            <p v-else class="text-[11px] text-base-content/50">No retries — max attempts is 1.</p>
          </div>
        </div>
      </div>

      <div v-else-if="activeTab === 'tasks'" class="card bg-base-100 border border-base-300">
        <div class="card-body p-0">
          <div class="flex flex-wrap items-center justify-between gap-2 px-4 py-3 border-b border-base-300">
            <p class="text-xs text-base-content/60">
              Showing up to 100 recent tasks in this queue.
              <span v-if="tasksLoading" class="ml-1">Loading…</span>
            </p>
            <button class="btn btn-outline btn-sm" type="button" @click="goToTasksScreen">Open Tasks screen</button>
          </div>
          <TaskTable
            :tasks="tasks"
            empty-text="No tasks in this queue yet."
            @inspect="inspectTask"
            @run="runTaskAction"
            @replay="replayTaskAction"
            @cancel="taskName => (confirmState = { kind: 'cancel-task', taskName })"
          />
        </div>
      </div>

      <div v-else-if="activeTab === 'failures'" class="flex flex-col gap-3">
        <div v-if="queueFailures.length" class="flex flex-col gap-3">
          <FailureGroupCard
            v-for="group in queueFailures"
            :key="group.id"
            :group="group"
            :max-attempts="maxAttempts"
            @retry="groupId => (confirmState = { kind: 'retry-group', groupId })"
          />
        </div>
        <div v-else class="card bg-base-100 border border-base-300">
          <div class="card-body flex-row items-center gap-3 py-6">
            <span class="inline-block size-2.5 rounded-full bg-success shrink-0" />
            <div>
              <p class="text-sm font-medium">No failed tasks</p>
              <p class="text-xs text-base-content/60">Nothing in this queue has given up after all retries.</p>
            </div>
          </div>
        </div>
      </div>

      <div v-else class="card bg-base-100 border border-base-300">
        <div class="card-body gap-4 text-xs">
          <section>
            <h4 class="text-xs font-semibold uppercase tracking-wide text-base-content/50 mb-2">Delivery</h4>
            <div class="grid grid-cols-1 sm:grid-cols-3 gap-3">
              <div><div class="text-base-content/50">Rate limit</div><div class="font-mono font-semibold">{{ queue.rateLimitPerSecond }} requests / sec</div></div>
              <div><div class="text-base-content/50">Burst allowance</div><div class="font-mono font-semibold">{{ queue.raw.queue.rateLimits.maxBurstSize }}</div></div>
              <div><div class="text-base-content/50">Max concurrent requests</div><div class="font-mono font-semibold">{{ queue.maxConcurrent }}</div></div>
            </div>
          </section>

          <section>
            <h4 class="text-xs font-semibold uppercase tracking-wide text-base-content/50 mb-2">Retries</h4>
            <div class="grid grid-cols-1 sm:grid-cols-3 gap-3">
              <div><div class="text-base-content/50">Max attempts</div><div class="font-mono font-semibold">{{ maxAttempts === -1 ? 'Unlimited' : maxAttempts }}</div></div>
              <div><div class="text-base-content/50">First retry delay</div><div class="font-mono font-semibold">{{ formatSecondsFromMs(queue.raw.queue.retryConfig.minBackoffMs) }}</div></div>
              <div><div class="text-base-content/50">Max retry delay</div><div class="font-mono font-semibold">{{ formatSecondsFromMs(queue.raw.queue.retryConfig.maxBackoffMs) }}</div></div>
              <div><div class="text-base-content/50">Retry delay growth</div><div class="font-mono font-semibold">{{ queue.raw.queue.retryConfig.maxDoublings }} doublings</div></div>
              <div class="sm:col-span-2">
                <div class="text-base-content/50">Don't retry on these status codes</div>
                <div class="font-mono font-semibold">
                  {{ queue.raw.queue.retryConfig.nonRetryableStatusCodes.length ? queue.raw.queue.retryConfig.nonRetryableStatusCodes.join(', ') : 'None' }}
                </div>
              </div>
            </div>
          </section>

          <section>
            <h4 class="text-xs font-semibold uppercase tracking-wide text-base-content/50 mb-2">Failure handling</h4>
            <div class="grid grid-cols-1 sm:grid-cols-3 gap-3">
              <div><div class="text-base-content/50">Pause deliveries after</div><div class="font-mono font-semibold">{{ queue.raw.queue.circuitBreakerConfig.failureThreshold }} consecutive failures</div></div>
              <div><div class="text-base-content/50">Resume deliveries after</div><div class="font-mono font-semibold">{{ formatSecondsFromMs(queue.raw.queue.circuitBreakerConfig.openDurationMs) }}</div></div>
              <div><div class="text-base-content/50">Alert webhook for failed tasks</div><div class="font-mono font-semibold break-all">{{ queue.raw.queue.deadLetterConfig.webhookUrl || 'Not set' }}</div></div>
            </div>
          </section>

          <section>
            <h4 class="text-xs font-semibold uppercase tracking-wide text-base-content/50 mb-2">Security &amp; duplicate protection</h4>
            <div class="grid grid-cols-1 sm:grid-cols-3 gap-3">
              <div><div class="text-base-content/50">Request signing secret</div><div class="font-mono font-semibold">{{ queue.raw.queue.pushAuthConfig.hmacSecret ? 'Configured' : 'Not set' }}</div></div>
              <div><div class="text-base-content/50">Bearer token</div><div class="font-mono font-semibold">{{ queue.raw.queue.pushAuthConfig.bearerToken ? 'Configured' : 'Not set' }}</div></div>
              <div><div class="text-base-content/50">Duplicate-protection window</div><div class="font-mono font-semibold">{{ formatSecondsFromMs(queue.raw.queue.tombstoneTtlMs) }}</div></div>
            </div>
          </section>

          <div>
            <button class="btn btn-outline btn-sm" type="button" @click="editOpen = true">Edit settings</button>
          </div>
        </div>
      </div>

      <QueueFormModal
        :open="editOpen"
        :queue="queue.raw"
        @close="editOpen = false"
        @saved="dashboard.refresh()"
      />
    </template>

    <TaskInspectorDrawer :open="drawerOpen" :detail="selectedDetail" @close="drawerOpen = false" />

    <ConfirmDialog
      :open="confirmState !== null"
      :title="confirmMeta.title"
      :description="confirmMeta.description"
      :confirm-label="confirmMeta.confirmLabel"
      :tone="confirmMeta.tone"
      @confirm="executeConfirm"
      @cancel="confirmState = null"
    />
  </div>
</template>
