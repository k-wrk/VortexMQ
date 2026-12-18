<script setup lang="ts">
import { computed } from 'vue'

const props = defineProps<{
  value: number
  max: number
}>()

const ratio = computed(() => (props.max > 0 ? Math.min(1, props.value / props.max) : 0))

const barClass = computed(() => {
  if (ratio.value >= 1) return 'bg-error'
  if (ratio.value >= 0.85) return 'bg-warning'
  return 'bg-base-content/40'
})
</script>

<template>
  <div class="flex items-center gap-2 whitespace-nowrap">
    <div class="h-1.5 w-16 rounded-full bg-base-300 overflow-hidden shrink-0">
      <div class="h-full rounded-full transition-all" :class="barClass" :style="{ width: `${ratio * 100}%` }" />
    </div>
    <span class="font-mono text-xs tabular-nums">{{ value }} / {{ max }}</span>
  </div>
</template>
