<script setup lang="ts">
import type { AttentionItem } from '../../../utils/queueModel'
import AttentionItemRow from './AttentionItem.vue'

withDefaults(defineProps<{ items: AttentionItem[]; hasQueues?: boolean }>(), {
  hasQueues: true
})

const emit = defineEmits<{
  (e: 'action', item: AttentionItem): void
}>()
</script>

<template>
  <section class="card bg-base-100 border border-base-300">
    <div class="card-body p-0">
      <div class="flex items-center justify-between px-4 py-3 border-b border-base-300">
        <h2 class="font-semibold text-sm">Needs attention</h2>
        <span v-if="items.length" class="badge badge-error badge-sm font-mono">{{ items.length }}</span>
      </div>

      <div v-if="items.length" class="divide-y divide-base-300">
        <AttentionItemRow
          v-for="item in items"
          :key="item.id"
          :item="item"
          @action="emit('action', $event)"
        />
      </div>

      <div v-else-if="hasQueues" class="flex items-center gap-3 px-4 py-6">
        <span class="inline-block size-2.5 rounded-full bg-success shrink-0" />
        <div>
          <p class="text-sm font-medium">All queues are healthy</p>
          <p class="text-xs text-base-content/60">No paused deliveries, no failed tasks, no failure spikes.</p>
        </div>
      </div>

      <p v-else class="px-4 py-6 text-xs text-base-content/50">
        No queues yet. Create your first queue in the Queues screen.
      </p>
    </div>
  </section>
</template>
