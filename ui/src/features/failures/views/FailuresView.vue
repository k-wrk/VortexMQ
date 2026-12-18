<script setup lang="ts">
import { computed, ref } from 'vue'
import { useDashboardStore } from '../../../stores/useDashboardStore'
import { useToastStore } from '../../../stores/useToastStore'
import { queueAction, replayBatch } from '../../../services/dashboardService'
import FailureGroupCard from '../components/FailureGroupCard.vue'
import PausedDeliveries from '../components/PausedDeliveries.vue'
import ConfirmDialog from '../../../components/ConfirmDialog.vue'

const dashboard = useDashboardStore()
const toast = useToastStore()

const confirmOpen = ref(false)
const pendingGroupId = ref<string | null>(null)
const confirmBusy = ref(false)

const pendingGroup = computed(() =>
  pendingGroupId.value ? dashboard.failureGroups.find(group => group.id === pendingGroupId.value) ?? null : null
)

const queueCount = computed(() => new Set(dashboard.failureGroups.map(group => group.queue)).size)

const confirmTitle = computed(() =>
  pendingGroup.value
    ? `Retry ${pendingGroup.value.tasks.length} failed tasks?`
    : `Retry all ${dashboard.failedTotal} failed tasks?`
)

const confirmDescription = computed(() => {
  if (pendingGroup.value) {
    const group = pendingGroup.value
    return `This sends ${group.tasks.length} requests to ${group.url} again. If it still returns ${group.errorLabel}, all of them will fail again.`
  }
  return `This sends every failed task again across ${queueCount.value} queues. Endpoints that are still failing will fail again.`
})

function askRetryGroup(groupId: string) {
  pendingGroupId.value = groupId
  confirmOpen.value = true
}

function askRetryAll() {
  pendingGroupId.value = null
  confirmOpen.value = true
}

async function confirmRetry() {
  if (confirmBusy.value) return
  confirmBusy.value = true
  try {
    if (pendingGroup.value) {
      const group = pendingGroup.value
      const res = await replayBatch(group.queue, group.taskNames)
      toast.success(`${res.affectedCount} tasks queued again for retry.`)
    } else {
      const byQueue = new Map<string, string[]>()
      for (const group of dashboard.failureGroups) {
        const names = byQueue.get(group.queue) ?? []
        names.push(...group.taskNames)
        byQueue.set(group.queue, names)
      }
      let affected = 0
      await Promise.all([...byQueue.entries()].map(async ([queue, names]) => {
        const res = await replayBatch(queue, names)
        affected += res.affectedCount
      }))
      toast.success(`${affected} tasks queued again for retry.`)
    }
    confirmOpen.value = false
    pendingGroupId.value = null
    await dashboard.refresh()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  } finally {
    confirmBusy.value = false
  }
}

async function resumeDeliveries(name: string) {
  try {
    await queueAction(name, 'reset-circuit')
    toast.success(`Deliveries resumed for ${name}.`)
    await dashboard.refresh()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

function maxAttemptsFor(queueName: string): number | undefined {
  return dashboard.findQueue(queueName)?.raw.queue.retryConfig.maxAttempts
}
</script>

<template>
  <div class="flex flex-col gap-4">
    <div class="flex flex-wrap items-center justify-between gap-2">
      <p class="text-sm text-base-content/70">
        <span class="font-semibold text-base-content">{{ dashboard.failedTotal }}</span>
        tasks gave up after all retries.
      </p>
      <button
        class="btn btn-primary btn-sm"
        type="button"
        :disabled="dashboard.failedTotal === 0"
        @click="askRetryAll"
      >
        Retry all failed
      </button>
    </div>

    <div v-if="dashboard.failureGroups.length" class="flex flex-col gap-3">
      <FailureGroupCard
        v-for="group in dashboard.failureGroups"
        :key="group.id"
        :group="group"
        :max-attempts="maxAttemptsFor(group.queue)"
        @retry="askRetryGroup"
      />
    </div>

    <div v-else class="card bg-base-100 border border-base-300">
      <div class="card-body flex-row items-center gap-3 py-6">
        <span class="inline-block size-2.5 rounded-full bg-success shrink-0" />
        <div>
          <p class="text-sm font-medium">Nothing has given up</p>
          <p class="text-xs text-base-content/60">Every task either succeeded or is still being retried.</p>
        </div>
      </div>
    </div>

    <PausedDeliveries :queues="dashboard.pausedQueues" @resume="resumeDeliveries" />

    <ConfirmDialog
      :open="confirmOpen"
      :title="confirmTitle"
      :description="confirmDescription"
      confirm-label="Retry now"
      tone="primary"
      @confirm="confirmRetry"
      @cancel="confirmOpen = false"
    />
  </div>
</template>
