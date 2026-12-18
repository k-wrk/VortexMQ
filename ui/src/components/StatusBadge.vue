<script setup lang="ts">
import type { Tone } from '../utils/queueModel'

defineProps<{
  label: string
  tone: Tone
}>()
</script>

<template>
  <span
    class="badge badge-soft badge-sm font-medium"
    :class="{
      'badge-success': tone === 'good',
      'badge-warning': tone === 'warning',
      'badge-error': tone === 'critical',
      'badge-neutral': tone === 'neutral'
    }"
  >
    {{ label }}
  </span>
</template>
