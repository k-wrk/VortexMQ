<script setup lang="ts">
import type { QueueSummary } from '../../../utils/queueModel'
import UsageBar from '../../../components/UsageBar.vue'
import StatusBadge from '../../../components/StatusBadge.vue'

defineProps<{ queues: QueueSummary[] }>()

const emit = defineEmits<{
  (e: 'open', name: string): void
}>()
</script>

<template>
  <section class="card bg-base-100 border border-base-300">
    <div class="card-body p-0">
      <div class="flex items-center justify-between px-4 py-3 border-b border-base-300">
        <h2 class="font-semibold text-sm">Queues</h2>
        <span class="text-xs text-base-content/50">Problems first</span>
      </div>

      <div class="overflow-x-auto">
        <table class="table table-sm">
          <thead>
            <tr>
              <th>Queue</th>
              <th>Status</th>
              <th>In progress</th>
              <th>Waiting</th>
              <th>Failed</th>
              <th>Succeeded</th>
              <th>Rate limit</th>
            </tr>
          </thead>
          <tbody>
            <tr v-if="!queues.length">
              <td colspan="7" class="text-center py-8 text-base-content/50">No queues yet. Create one in Queues.</td>
            </tr>
            <tr
              v-for="queue in queues"
              :key="queue.name"
              class="hover:bg-base-200 cursor-pointer"
              @click="emit('open', queue.name)"
            >
              <td class="font-mono font-semibold whitespace-nowrap">{{ queue.name }}</td>
              <td class="whitespace-nowrap">
                <StatusBadge
                  v-if="!queue.running"
                  label="Paused"
                  tone="warning"
                />
                <StatusBadge
                  v-else-if="queue.deliveriesPaused"
                  label="Deliveries paused"
                  tone="critical"
                />
                <StatusBadge v-else label="Healthy" tone="good" />
              </td>
              <td><UsageBar :value="queue.inProgress" :max="queue.maxConcurrent" /></td>
              <td class="font-mono tabular-nums">{{ queue.waiting }}</td>
              <td class="font-mono tabular-nums">
                <span v-if="queue.failed > 0" class="badge badge-error badge-soft badge-sm">{{ queue.failed }}</span>
                <span v-else class="text-base-content/40">0</span>
              </td>
              <td class="font-mono tabular-nums text-base-content/60">{{ queue.succeeded }}</td>
              <td class="font-mono tabular-nums text-xs text-base-content/60 whitespace-nowrap">
                {{ queue.rateLimitPerSecond }} / sec
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </section>
</template>
