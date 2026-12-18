<script setup lang="ts">
import { useToastStore } from '../stores/useToastStore'

const toast = useToastStore()
</script>

<template>
  <div class="toast toast-end toast-bottom z-50">
    <div
      v-for="item in toast.toasts"
      :key="item.id"
      role="alert"
      class="alert text-xs py-2.5 px-4 shadow-lg flex items-center gap-2"
      :class="item.kind === 'error' ? 'alert-error' : item.kind === 'info' ? 'alert-info' : 'alert-success'"
    >
      <span>{{ item.message }}</span>
      <button class="btn btn-ghost btn-xs" type="button" @click="toast.dismiss(item.id)">Dismiss</button>
    </div>
  </div>
</template>
