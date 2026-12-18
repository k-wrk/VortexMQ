<script setup lang="ts">
import type { MetricTileModel } from '../utils/queueModel'
import Sparkline from './Sparkline.vue'

defineProps<{ metric: MetricTileModel }>()
</script>

<template>
  <div class="card bg-base-100 border border-base-300">
    <div class="card-body p-4 gap-2">
      <div class="text-xs text-base-content/60">{{ metric.label }}</div>
      <div class="text-2xl font-semibold tabular-nums">{{ metric.value }}</div>
      <Sparkline v-if="metric.points.length >= 2" :points="metric.points" :tone="metric.tone" />
      <div class="text-[11px] text-base-content/50 mt-auto">{{ metric.sublabel }}</div>
    </div>
  </div>
</template>
