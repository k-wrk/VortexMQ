<script setup lang="ts">
import type { ActivityItem } from '../../../utils/queueModel'
import { formatClock } from '../../../utils/format'
import ToneDot from '../../../components/ToneDot.vue'

withDefaults(defineProps<{ events: ActivityItem[]; showHeader?: boolean; emptyText?: string }>(), {
  showHeader: true,
  emptyText: 'Waiting for live events…'
})
</script>

<template>
  <section class="card bg-base-100 border border-base-300">
    <div class="card-body p-0">
      <div v-if="showHeader" class="flex items-center justify-between px-4 py-3 border-b border-base-300">
        <h2 class="font-semibold text-sm">Recent activity</h2>
        <span class="text-xs text-base-content/50">Live</span>
      </div>

      <div v-if="events.length" class="divide-y divide-base-300" :class="showHeader ? 'max-h-96 overflow-y-auto' : ''">
        <div v-for="event in events" :key="event.id" class="flex items-start gap-2.5 px-4 py-2.5">
          <ToneDot class="mt-1.5" :tone="event.tone" />
          <div class="min-w-0 flex-1">
            <p class="text-xs text-base-content/80">{{ event.sentence }}</p>
            <p class="text-[11px] font-mono text-base-content/50 mt-0.5">
              {{ event.queue }} · {{ formatClock(event.atMs) }}
            </p>
          </div>
        </div>
      </div>
      <p v-else class="px-4 py-8 text-center text-xs text-base-content/50">{{ emptyText }}</p>
    </div>
  </section>
</template>
