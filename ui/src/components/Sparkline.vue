<script setup lang="ts">
import { computed } from 'vue'
import type { Tone } from '../utils/queueModel'

const props = defineProps<{
  points: number[]
  tone: Tone
}>()

const strokeClass = computed(() => ({
  neutral: 'stroke-base-content/40',
  good: 'stroke-success',
  warning: 'stroke-warning',
  critical: 'stroke-error'
}[props.tone]))

const polyline = computed(() => {
  const points = props.points
  if (points.length < 2) return ''
  const max = Math.max(...points)
  const min = Math.min(...points)
  const span = max - min || 1
  return points
    .map((value, index) => {
      const x = (index / (points.length - 1)) * 100
      const y = 22 - ((value - min) / span) * 20
      return `${x.toFixed(2)},${y.toFixed(2)}`
    })
    .join(' ')
})
</script>

<template>
  <svg class="w-full h-7 overflow-visible" viewBox="0 0 100 24" preserveAspectRatio="none" aria-hidden="true">
    <polyline
      :points="polyline"
      fill="none"
      :class="strokeClass"
      stroke-width="1.75"
      stroke-linecap="round"
      stroke-linejoin="round"
      vector-effect="non-scaling-stroke"
    />
  </svg>
</template>
