<script setup lang="ts">
import { useRouter } from 'vue-router'
import { useDashboardStore } from '../../../stores/useDashboardStore'
import { useToastStore } from '../../../stores/useToastStore'
import { queueAction } from '../../../services/dashboardService'
import type { AttentionItem } from '../../../utils/queueModel'
import AttentionList from '../components/AttentionList.vue'
import QueueTable from '../components/QueueTable.vue'
import MetricTile from '../../../components/MetricTile.vue'

const router = useRouter()
const dashboard = useDashboardStore()
const toast = useToastStore()

async function handleAction(item: AttentionItem) {
  if (item.action === 'review') {
    router.push('/failures')
    return
  }
  if (item.action === 'open-queue') {
    router.push(`/queues/${encodeURIComponent(item.queue)}`)
    return
  }
  try {
    if (item.action === 'resume-circuit') {
      await queueAction(item.queue, 'reset-circuit')
      toast.success(`Deliveries resumed for ${item.queue}.`)
    } else if (item.action === 'resume-queue') {
      await queueAction(item.queue, 'resume')
      toast.success(`Queue ${item.queue} resumed.`)
    }
    await dashboard.refresh()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

function openQueue(name: string) {
  router.push(`/queues/${encodeURIComponent(name)}`)
}
</script>

<template>
  <div v-if="!dashboard.initialized && dashboard.loading" class="flex flex-col gap-4" aria-busy="true">
    <div class="skeleton h-24 w-full" />
    <div class="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-4">
      <div v-for="n in 4" :key="n" class="skeleton h-28 w-full" />
    </div>
    <div class="skeleton h-64 w-full" />
  </div>

  <div v-else class="flex flex-col gap-4">
    <AttentionList :items="dashboard.attention" :has-queues="dashboard.queues.length > 0" @action="handleAction" />

    <div class="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-4">
      <MetricTile v-for="metric in dashboard.metricTiles" :key="metric.id" :metric="metric" />
    </div>

    <QueueTable :queues="dashboard.sortedQueues" @open="openQueue" />
  </div>
</template>
