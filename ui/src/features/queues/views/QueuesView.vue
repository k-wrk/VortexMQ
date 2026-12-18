<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { useDashboardStore } from '../../../stores/useDashboardStore'
import { useToastStore } from '../../../stores/useToastStore'
import { deleteQueue, queueAction } from '../../../services/dashboardService'
import type { QueueResponse } from '../../../services/apiTypes'
import QueueFormModal from '../components/QueueFormModal.vue'
import ConfirmDialog from '../../../components/ConfirmDialog.vue'
import StatusBadge from '../../../components/StatusBadge.vue'
import UsageBar from '../../../components/UsageBar.vue'
import { circuitLabel, type QueueSummary } from '../../../utils/queueModel'

const router = useRouter()
const dashboard = useDashboardStore()
const toast = useToastStore()

const modalOpen = ref(false)
const editingQueue = ref<QueueResponse | null>(null)
const pendingDelete = ref<string | null>(null)

const queues = computed(() => [...dashboard.queues].sort((a, b) => a.name.localeCompare(b.name)))

function openNew() {
  editingQueue.value = null
  modalOpen.value = true
}

function openEdit(queue: QueueSummary) {
  editingQueue.value = queue.raw
  modalOpen.value = true
}

async function handleSaved() {
  await dashboard.refresh()
}

async function togglePause(queue: QueueSummary) {
  try {
    await queueAction(queue.name, queue.running ? 'pause' : 'resume')
    toast.success(queue.running ? `Queue ${queue.name} paused.` : `Queue ${queue.name} resumed.`)
    await dashboard.refresh()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

async function resetCircuit(queue: QueueSummary) {
  try {
    await queueAction(queue.name, 'reset-circuit')
    toast.success(`Deliveries resumed for ${queue.name}.`)
    await dashboard.refresh()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

async function confirmDelete() {
  if (!pendingDelete.value) return
  try {
    await deleteQueue(pendingDelete.value)
    toast.success(`Queue ${pendingDelete.value} deleted.`)
    pendingDelete.value = null
    await dashboard.refresh()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

function openTasks(queue: QueueSummary) {
  router.push({ path: '/tasks', query: { queue: queue.name } })
}

function openDetails(queue: QueueSummary) {
  router.push(`/queues/${encodeURIComponent(queue.name)}`)
}
</script>

<template>
  <div class="flex flex-col gap-4">
    <div class="flex flex-wrap items-center justify-between gap-2">
      <p class="text-sm text-base-content/70">
        {{ queues.length }} {{ queues.length === 1 ? 'queue' : 'queues' }} configured.
      </p>
      <button class="btn btn-primary btn-sm" type="button" @click="openNew">+ New Queue</button>
    </div>

    <div v-if="!queues.length" class="card bg-base-100 border border-base-300">
      <div class="card-body text-center py-10 text-base-content/50">
        No queues configured. Click <strong>+ New Queue</strong> to create one.
      </div>
    </div>

    <div v-else class="grid grid-cols-1 lg:grid-cols-2 gap-4">
      <div v-for="queue in queues" :key="queue.name" class="card bg-base-100 border border-base-300 shadow-xs">
        <div class="card-body p-5 gap-4">
          <div class="flex items-start justify-between gap-2">
            <div class="min-w-0">
              <h3 class="font-mono font-bold text-sm truncate">{{ queue.name }}</h3>
              <p class="text-xs text-base-content/60 mt-0.5">
                Rate limit {{ queue.rateLimitPerSecond }}/s · Burst {{ queue.raw.queue.rateLimits.maxBurstSize }} ·
                Max {{ queue.raw.queue.retryConfig.maxAttempts }} attempts
              </p>
            </div>
            <div class="flex flex-wrap items-center justify-end gap-1.5 shrink-0">
              <StatusBadge :label="queue.running ? 'Running' : 'Paused'" :tone="queue.running ? 'good' : 'warning'" />
              <StatusBadge
                v-if="queue.circuitState !== 'CLOSED'"
                :label="circuitLabel(queue.circuitState)"
                :tone="queue.circuitState === 'OPEN' ? 'critical' : 'warning'"
              />
            </div>
          </div>

          <div class="grid grid-cols-4 gap-2 bg-base-200/70 border border-base-300 rounded-box p-3">
            <div>
              <div class="text-[10px] text-base-content/60">Waiting</div>
              <div class="font-mono font-bold text-sm">{{ queue.waiting }}</div>
            </div>
            <div>
              <div class="text-[10px] text-base-content/60">In progress</div>
              <div class="font-mono font-bold text-sm">{{ queue.inProgress }}/{{ queue.maxConcurrent }}</div>
            </div>
            <div>
              <div class="text-[10px] text-base-content/60">Succeeded</div>
              <div class="font-mono font-bold text-sm">{{ queue.succeeded }}</div>
            </div>
            <div>
              <div class="text-[10px] text-base-content/60">Failed</div>
              <div class="font-mono font-bold text-sm">{{ queue.failed }}</div>
            </div>
          </div>

          <div class="flex flex-wrap items-center gap-1.5">
            <button class="btn btn-outline btn-xs" type="button" @click="openDetails(queue)">Details</button>
            <button class="btn btn-outline btn-xs" type="button" @click="openTasks(queue)">Tasks</button>
            <button class="btn btn-outline btn-xs" type="button" @click="openEdit(queue)">Edit</button>
            <button class="btn btn-outline btn-xs" type="button" @click="togglePause(queue)">
              {{ queue.running ? 'Pause' : 'Resume' }}
            </button>
            <button
              v-if="queue.circuitState !== 'CLOSED'"
              class="btn btn-outline btn-xs"
              type="button"
              @click="resetCircuit(queue)"
            >
              Resume deliveries
            </button>
            <button
              class="btn btn-soft btn-error btn-xs ml-auto"
              type="button"
              @click="pendingDelete = queue.name"
            >
              Delete
            </button>
          </div>
        </div>
      </div>
    </div>

    <QueueFormModal
      :open="modalOpen"
      :queue="editingQueue"
      @close="modalOpen = false"
      @saved="handleSaved"
    />

    <ConfirmDialog
      :open="pendingDelete !== null"
      :title="`Delete queue ${pendingDelete}?`"
      description="This permanently removes the queue and its stored tasks and schedules. This cannot be undone."
      confirm-label="Delete queue"
      tone="danger"
      @confirm="confirmDelete"
      @cancel="pendingDelete = null"
    />
  </div>
</template>
