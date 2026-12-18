<script setup lang="ts">
import type { QueueSummary } from '../../../utils/queueModel'

defineProps<{ queues: QueueSummary[] }>()

const emit = defineEmits<{
  (e: 'resume', name: string): void
}>()
</script>

<template>
  <section class="card bg-base-100 border border-base-300">
    <div class="card-body p-0">
      <div class="flex items-center justify-between px-4 py-3 border-b border-base-300">
        <h2 class="font-semibold text-sm">Paused deliveries</h2>
        <span v-if="queues.length" class="badge badge-error badge-sm font-mono">{{ queues.length }}</span>
      </div>

      <div v-if="queues.length" class="divide-y divide-base-300">
        <div v-for="queue in queues" :key="queue.name" class="flex items-start gap-3 px-4 py-3">
          <div class="min-w-0 flex-1">
            <p class="text-sm font-semibold">{{ queue.name }}</p>
            <p class="text-xs text-base-content/70 mt-0.5">
              Paused after {{ queue.pauseReason }}. VortexMQ will try again
              {{ queue.resumesInMs !== null ? `in ${Math.ceil(queue.resumesInMs / 1000)}s` : 'shortly' }}.
            </p>
          </div>
          <button class="btn btn-outline btn-xs shrink-0" type="button" @click="emit('resume', queue.name)">
            Resume now
          </button>
        </div>
      </div>

      <p v-else class="px-4 py-6 text-xs text-base-content/50">No queues have paused deliveries.</p>
    </div>
  </section>
</template>
