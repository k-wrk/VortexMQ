<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'

const props = withDefaults(defineProps<{
  open: boolean
  title: string
  maxWidth?: string
}>(), {
  maxWidth: 'max-w-xl'
})

const emit = defineEmits<{
  (e: 'close'): void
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
  <dialog ref="dialog" class="modal" @cancel.prevent="emit('close')">
    <div class="modal-box" :class="maxWidth">
      <div class="flex items-center justify-between mb-3">
        <h3 class="font-bold text-base">{{ title }}</h3>
        <button class="btn btn-ghost btn-xs btn-circle" type="button" aria-label="Close" @click="emit('close')">✕</button>
      </div>
      <slot />
    </div>
    <form method="dialog" class="modal-backdrop"><button type="button" @click="emit('close')">close</button></form>
  </dialog>
</template>
