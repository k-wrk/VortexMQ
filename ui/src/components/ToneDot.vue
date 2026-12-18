<script setup lang="ts">
import type { Tone } from '../utils/queueModel'

defineProps<{ tone: Tone }>()
</script>

<template>
  <span
    class="inline-block size-2 rounded-full shrink-0"
    :class="{
      'bg-success': tone === 'good',
      'bg-warning': tone === 'warning',
      'bg-error': tone === 'critical',
      'bg-base-content/30': tone === 'neutral'
    }"
  />
</template>
