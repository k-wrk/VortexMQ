<script setup lang="ts">
import { ref, watch } from 'vue'
import BaseModal from '../../../components/BaseModal.vue'
import { useToastStore } from '../../../stores/useToastStore'
import { createTask } from '../../../services/taskService'
import type { Task } from '../../../services/apiTypes'

const props = defineProps<{
  open: boolean
  queues: string[]
  defaultUrl?: string
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'saved', task: Task): void
}>()

const toast = useToastStore()
const error = ref<string | null>(null)
const saving = ref(false)

const queueName = ref('')
const taskName = ref('')
const method = ref('POST')
const priority = ref(0)
const delaySeconds = ref(0)
const timeoutSeconds = ref(30)
const url = ref('')
const body = ref('{"orderId": "ORD-9021", "amount": 249.90}')

watch(
  () => props.open,
  open => {
    if (!open) return
    error.value = null
    queueName.value = props.queues[0] || ''
    taskName.value = ''
    method.value = 'POST'
    priority.value = 0
    delaySeconds.value = 0
    timeoutSeconds.value = 30
    body.value = '{"orderId": "ORD-9021", "amount": 249.90}'
    url.value = props.defaultUrl || ''
  },
  { immediate: true }
)

async function submit() {
  if (saving.value) return
  error.value = null
  if (!queueName.value) {
    error.value = 'Create a queue first.'
    return
  }
  saving.value = true
  try {
    const delay = Number(delaySeconds.value) || 0
    const timeout = Number(timeoutSeconds.value) || 30
    const created = await createTask(queueName.value, {
      name: taskName.value.trim() || null,
      priority: Number(priority.value) || 0,
      delaySeconds: delay > 0 ? delay : null,
      dispatchDeadlineMs: Math.round(timeout * 1000),
      httpRequest: {
        method: method.value,
        url: url.value.trim(),
        headers: {},
        body: body.value
      }
    })
    toast.success(`Task ${created.taskName} enqueued in ${queueName.value}.`)
    emit('saved', created)
    emit('close')
  } catch (err) {
    error.value = err instanceof Error ? err.message : String(err)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <BaseModal :open="open" title="Enqueue HTTP push task" max-width="max-w-xl" @close="emit('close')">
    <form class="flex flex-col gap-3" @submit.prevent="submit">
      <div v-if="error" role="alert" class="alert alert-error alert-soft text-xs">{{ error }}</div>

      <div class="grid grid-cols-1 sm:grid-cols-2 gap-3">
        <fieldset class="fieldset">
          <legend class="fieldset-legend">Queue</legend>
          <select v-model="queueName" class="select select-sm w-full font-mono" required>
            <option v-for="name in queues" :key="name" :value="name">{{ name }}</option>
          </select>
        </fieldset>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">Task ID (optional — prevents duplicates)</legend>
          <input v-model="taskName" class="input input-sm w-full font-mono" type="text" placeholder="order-9021">
        </fieldset>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">HTTP method</legend>
          <select v-model="method" class="select select-sm w-full">
            <option value="POST">POST</option>
            <option value="PUT">PUT</option>
            <option value="PATCH">PATCH</option>
            <option value="GET">GET</option>
            <option value="DELETE">DELETE</option>
          </select>
        </fieldset>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">Priority (-100 to 100)</legend>
          <input v-model.number="priority" class="input input-sm w-full font-mono" type="number" min="-100" max="100">
        </fieldset>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">Delay (seconds)</legend>
          <input v-model.number="delaySeconds" class="input input-sm w-full font-mono" type="number" min="0">
        </fieldset>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">Request timeout (seconds)</legend>
          <input v-model.number="timeoutSeconds" class="input input-sm w-full font-mono" type="number" min="0.1" max="600">
        </fieldset>
        <fieldset class="fieldset sm:col-span-2">
          <legend class="fieldset-legend">Destination URL</legend>
          <input v-model="url" class="input input-sm w-full font-mono" type="url" required placeholder="https://api.example.com/webhooks/process">
        </fieldset>
        <fieldset class="fieldset sm:col-span-2">
          <legend class="fieldset-legend">JSON payload</legend>
          <textarea v-model="body" class="textarea textarea-sm w-full font-mono" rows="4" />
        </fieldset>
      </div>

      <div class="modal-action mt-1">
        <button class="btn btn-ghost btn-sm" type="button" @click="emit('close')">Cancel</button>
        <button class="btn btn-primary btn-sm" type="submit" :disabled="saving">
          {{ saving ? 'Enqueuing…' : 'Enqueue task' }}
        </button>
      </div>
    </form>
  </BaseModal>
</template>
