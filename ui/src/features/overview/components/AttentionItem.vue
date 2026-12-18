<script setup lang="ts">
import type { AttentionItem } from '../../../utils/queueModel'
import ToneDot from '../../../components/ToneDot.vue'

defineProps<{ item: AttentionItem }>()

const emit = defineEmits<{
  (e: 'action', item: AttentionItem): void
}>()
</script>

<template>
  <div class="flex items-start gap-3 px-4 py-3">
    <ToneDot class="mt-1.5" :tone="item.severity === 'critical' ? 'critical' : 'warning'" />
    <div class="min-w-0 flex-1">
      <div class="flex flex-wrap items-baseline gap-x-2">
        <span class="text-sm font-semibold">{{ item.title }}</span>
        <span class="font-mono text-xs text-base-content/60">{{ item.queue }}</span>
      </div>
      <p class="text-xs text-base-content/70 mt-0.5">{{ item.detail }}</p>
    </div>
    <button class="btn btn-outline btn-xs shrink-0" type="button" @click="emit('action', item)">
      {{ item.actionLabel }}
    </button>
  </div>
</template>
