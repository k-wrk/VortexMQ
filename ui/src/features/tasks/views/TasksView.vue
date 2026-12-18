<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useDashboardStore } from '../../../stores/useDashboardStore'
import { useToastStore } from '../../../stores/useToastStore'
import { useAuthStore } from '../../../stores/useAuthStore'
import {
  cancelTask,
  fetchTaskDetail,
  fetchTasks,
  fetchTombstones,
  purgeQueue,
  replayAllFailed,
  replayTask,
  runTask
} from '../../../services/taskService'
import type { Task, TaskDetailResponse, TaskState, TombstoneInfo } from '../../../services/apiTypes'
import { formatDateTime, formatRelative } from '../../../utils/format'
import TaskTable from '../components/TaskTable.vue'
import TaskInspectorDrawer from '../components/TaskInspectorDrawer.vue'
import TaskFormModal from '../components/TaskFormModal.vue'
import ConfirmDialog from '../../../components/ConfirmDialog.vue'

type Tab = '' | TaskState | 'TOMBSTONES'

type ConfirmState =
  | { kind: 'cancel-task'; taskName: string }
  | { kind: 'replay-all' }
  | { kind: 'purge' }
  | null

const route = useRoute()
const router = useRouter()
const dashboard = useDashboardStore()
const toast = useToastStore()
const auth = useAuthStore()

const selectedQueue = ref<string>('')
const activeTab = ref<Tab>('')
const search = ref('')
const tasks = ref<Task[]>([])
const tombstones = ref<TombstoneInfo[]>([])
const loading = ref(false)
const drawerOpen = ref(false)
const selectedDetail = ref<TaskDetailResponse | null>(null)
const createOpen = ref(false)
const confirmState = ref<ConfirmState>(null)

let timer: number | null = null

const tabs: { id: Tab; label: string }[] = [
  { id: '', label: 'All' },
  { id: 'SCHEDULED', label: 'Waiting' },
  { id: 'DISPATCHING', label: 'Sending' },
  { id: 'SUCCEEDED', label: 'Succeeded' },
  { id: 'DEAD_LETTER', label: 'Failed' },
  { id: 'CANCELED', label: 'Canceled' },
  { id: 'TOMBSTONES', label: 'Rejected duplicates' }
]

const queueNames = computed(() => dashboard.queues.map(queue => queue.name).sort((a, b) => a.localeCompare(b)))
const selectedQueueData = computed(() => dashboard.findQueue(selectedQueue.value))
const defaultTaskUrl = computed(() =>
  auth.demoMode ? `${window.location.origin}/api/v1/mock-worker?status=200&delayMs=100` : ''
)

const filteredTasks = computed(() => {
  const query = search.value.trim().toLowerCase()
  if (!query) return tasks.value
  return tasks.value.filter(task =>
    task.taskName.toLowerCase().includes(query) ||
    task.httpRequest.url.toLowerCase().includes(query)
  )
})

const confirmMeta = computed(() => {
  const state = confirmState.value
  if (!state) return { title: '', description: '', confirmLabel: '', tone: 'primary' as 'primary' | 'danger' }
  if (state.kind === 'cancel-task') {
    return {
      title: `Cancel task ${state.taskName}?`,
      description: 'The task will not be delivered. Its task ID stays protected from duplicates until the duplicate-protection window expires.',
      confirmLabel: 'Cancel task',
      tone: 'danger' as const
    }
  }
  if (state.kind === 'replay-all') {
    return {
      title: 'Retry all failed tasks?',
      description: `This sends every failed task in ${selectedQueue.value} again. Endpoints that are still failing will fail again.`,
      confirmLabel: 'Retry all',
      tone: 'primary' as const
    }
  }
  return {
    title: 'Delete all waiting tasks?',
    description: `This cancels every waiting task in ${selectedQueue.value}. This cannot be undone.`,
    confirmLabel: 'Delete waiting tasks',
    tone: 'danger' as const
  }
})

async function loadTasks(showLoading = false) {
  if (!selectedQueue.value || !auth.canConnect) {
    tasks.value = []
    tombstones.value = []
    return
  }
  if (showLoading) loading.value = true
  try {
    if (activeTab.value === 'TOMBSTONES') {
      const res = await fetchTombstones(selectedQueue.value)
      tombstones.value = res.tombstones || []
      tasks.value = []
    } else {
      tasks.value = await fetchTasks(selectedQueue.value, activeTab.value)
      tombstones.value = []
    }
  } catch (error) {
    if (showLoading) toast.error(error instanceof Error ? error.message : String(error))
  } finally {
    loading.value = false
  }
}

function initializeQueue() {
  const fromQuery = typeof route.query.queue === 'string' ? route.query.queue : ''
  if (fromQuery && queueNames.value.includes(fromQuery)) {
    selectedQueue.value = fromQuery
    return
  }
  if (selectedQueue.value && queueNames.value.includes(selectedQueue.value)) return
  selectedQueue.value = queueNames.value[0] || ''
}

watch(
  () => dashboard.queues.map(queue => queue.name).join(','),
  () => {
    initializeQueue()
  }
)

watch([selectedQueue, activeTab], () => {
  void loadTasks(true)
})

onMounted(() => {
  initializeQueue()
  void loadTasks(true)
  timer = window.setInterval(() => {
    if (document.visibilityState === 'visible') void loadTasks()
  }, 2500)
})

onBeforeUnmount(() => {
  if (timer !== null) window.clearInterval(timer)
})

async function inspectTask(taskName: string) {
  if (!selectedQueue.value) return
  try {
    selectedDetail.value = await fetchTaskDetail(selectedQueue.value, taskName)
    drawerOpen.value = true
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

async function runTaskAction(taskName: string) {
  try {
    await runTask(selectedQueue.value, taskName)
    toast.success(`Task ${taskName} will run now.`)
    await Promise.all([loadTasks(), dashboard.refresh()])
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

async function replayTaskAction(taskName: string) {
  try {
    await replayTask(selectedQueue.value, taskName)
    toast.success(`Task ${taskName} queued again.`)
    await Promise.all([loadTasks(), dashboard.refresh()])
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

async function executeConfirm() {
  const state = confirmState.value
  if (!state || !selectedQueue.value) return
  try {
    if (state.kind === 'cancel-task') {
      await cancelTask(selectedQueue.value, state.taskName)
      toast.success(`Task ${state.taskName} canceled.`)
    } else if (state.kind === 'replay-all') {
      const res = await replayAllFailed(selectedQueue.value)
      toast.success(`${res.affectedCount} failed tasks queued again for retry.`)
    } else {
      const res = await purgeQueue(selectedQueue.value)
      toast.success(`${res.affectedCount} waiting tasks deleted.`)
    }
    confirmState.value = null
    await Promise.all([loadTasks(), dashboard.refresh()])
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

function onTaskSaved() {
  void loadTasks()
  void dashboard.refresh()
}

function goQueues() {
  router.push('/queues')
}
</script>

<template>
  <div class="flex flex-col gap-4">
    <div v-if="!queueNames.length" class="card bg-base-100 border border-base-300">
      <div class="card-body items-center text-center py-10 gap-3">
        <p class="text-sm text-base-content/60">Create a queue before enqueueing tasks.</p>
        <button class="btn btn-primary btn-sm" type="button" @click="goQueues">Go to Queues</button>
      </div>
    </div>

    <template v-else>
      <div class="card bg-base-100 border border-base-300">
        <div class="card-body p-0">
          <div class="flex flex-wrap items-center justify-between gap-2 px-4 py-3 bg-base-200/50 border-b border-base-300">
            <div class="flex flex-wrap items-center gap-2">
              <select
                v-model="selectedQueue"
                class="select select-sm font-mono w-56"
                aria-label="Filter by queue"
              >
                <option v-for="name in queueNames" :key="name" :value="name">{{ name }}</option>
              </select>
              <input
                v-model="search"
                class="input input-sm w-64"
                type="search"
                placeholder="Search task ID or URL…"
              >
            </div>
            <div class="flex flex-wrap items-center gap-2">
              <button class="btn btn-primary btn-sm" type="button" @click="createOpen = true">+ New Task</button>
              <button
                class="btn btn-outline btn-sm"
                type="button"
                :disabled="!(selectedQueueData?.failed)"
                @click="confirmState = { kind: 'replay-all' }"
              >
                Retry all failed
              </button>
              <button
                class="btn btn-soft btn-error btn-sm"
                type="button"
                @click="confirmState = { kind: 'purge' }"
              >
                Delete all waiting
              </button>
            </div>
          </div>

          <div role="tablist" class="tabs tabs-border px-3 border-b border-base-300 overflow-x-auto flex-nowrap">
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

          <div v-if="activeTab === 'TOMBSTONES'">
            <div class="px-4 py-2.5 text-xs text-base-content/60 border-b border-base-300">
              Task IDs in this window are protected from duplicates. Reusing one returns HTTP 409.
            </div>
            <div class="overflow-x-auto">
              <table class="table table-sm">
                <thead>
                  <tr>
                    <th>Task ID</th>
                    <th>Created</th>
                    <th>Protection expires</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-if="!tombstones.length">
                    <td colspan="3" class="text-center py-8 text-base-content/50">
                      No rejected duplicates in this queue.
                    </td>
                  </tr>
                  <tr v-for="tombstone in tombstones" :key="tombstone.taskName">
                    <td class="font-mono font-semibold">{{ tombstone.taskName }}</td>
                    <td class="font-mono text-base-content/60 whitespace-nowrap">{{ formatDateTime(tombstone.createdAtMs) }}</td>
                    <td class="font-mono whitespace-nowrap">
                      {{ formatDateTime(tombstone.expiresAtMs) }} ({{ formatRelative(tombstone.expiresAtMs) }})
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>

          <div v-else>
            <div v-if="loading" class="px-4 py-2 text-xs text-base-content/50">Loading tasks…</div>
            <TaskTable
              :tasks="filteredTasks"
              :empty-text="search ? 'No tasks match the current filter.' : 'No tasks in this state yet.'"
              @inspect="inspectTask"
              @run="runTaskAction"
              @replay="replayTaskAction"
              @cancel="taskName => (confirmState = { kind: 'cancel-task', taskName })"
            />
          </div>
        </div>
      </div>
    </template>

    <TaskFormModal
      :open="createOpen"
      :queues="queueNames"
      :default-url="defaultTaskUrl"
      @close="createOpen = false"
      @saved="onTaskSaved"
    />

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
