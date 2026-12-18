<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'

const props = defineProps<{
  open: boolean
  title: string
  description: string
  confirmLabel: string
  tone: 'danger' | 'primary'
}>()

const emit = defineEmits<{
  (e: 'confirm'): void
  (e: 'cancel'): void
}>()

const dialog = ref<HTMLDialogElement | null>(null)

function sync() {
  if (!dialog.value) return
  if (props.open && !dialog.value.open) dialog.value.showModal()
  else if (!props.open && dialog.value.open) dialog.value.close()
}

watch(() => props.open, sync)
onMounted(sync)
</script>

<template>
  <dialog ref="dialog" class="modal" @cancel.prevent="emit('cancel')">
    <div class="modal-box max-w-md">
      <h3 class="font-semibold text-base">{{ title }}</h3>
      <p class="text-sm text-base-content/70 mt-2">{{ description }}</p>
      <div class="modal-action">
        <button class="btn btn-ghost btn-sm" type="button" @click="emit('cancel')">Cancel</button>
        <button
          class="btn btn-sm"
          :class="tone === 'danger' ? 'btn-error' : 'btn-primary'"
          type="button"
          @click="emit('confirm')"
        >
          {{ confirmLabel }}
        </button>
      </div>
    </div>
    <form method="dialog" class="modal-backdrop"><button type="button" @click="emit('cancel')">close</button></form>
  </dialog>
</template>
