<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import BaseModal from '../../../components/BaseModal.vue'
import { useToastStore } from '../../../stores/useToastStore'
import { createSchedule, updateSchedule } from '../../../services/scheduleService'
import type { Schedule } from '../../../services/apiTypes'

const props = defineProps<{
  open: boolean
  queues: string[]
  schedule?: Schedule | null
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'saved', schedule: Schedule): void
}>()

const toast = useToastStore()
const error = ref<string | null>(null)
const saving = ref(false)

const name = ref('')
const queueName = ref('')
const cronExpression = ref('*/5 * * * *')
const timezone = ref('UTC')
const method = ref('POST')
const priority = ref(0)
const timeoutSeconds = ref(30)
const url = ref('')
const body = ref('{"source": "vortexmq-cron"}')

const isEditing = computed(() => Boolean(props.schedule))

watch(
  () => [props.open, props.schedule] as const,
  ([open]) => {
    if (!open) return
    error.value = null
    const existing = props.schedule
    name.value = existing?.name || ''
    queueName.value = existing?.queueName || props.queues[0] || ''
    cronExpression.value = existing?.cronExpression || '*/5 * * * *'
    timezone.value = existing?.timezone || 'UTC'
    method.value = existing?.httpRequest.method || 'POST'
    priority.value = existing?.priority ?? 0
    timeoutSeconds.value = existing ? (existing.dispatchDeadlineMs || 30000) / 1000 : 30
    url.value = existing?.httpRequest.url || ''
    body.value = existing?.httpRequest.body || '{"source": "vortexmq-cron"}'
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
    const request = {
      name: name.value.trim(),
      queueName: queueName.value,
      cronExpression: cronExpression.value.trim(),
      timezone: timezone.value.trim() || 'UTC',
      priority: Number(priority.value) || 0,
      dispatchDeadlineMs: Math.round((Number(timeoutSeconds.value) || 30) * 1000),
      httpRequest: {
        method: method.value,
        url: url.value.trim(),
        headers: {},
        body: body.value || null
      }
    }
    const saved = props.schedule
      ? await updateSchedule(props.schedule.name, {
          queueName: request.queueName,
          cronExpression: request.cronExpression,
          timezone: request.timezone,
          priority: request.priority,
          dispatchDeadlineMs: request.dispatchDeadlineMs,
          httpRequest: request.httpRequest
        })
      : await createSchedule(request)
    toast.success(props.schedule ? `Schedule ${saved.name} updated.` : `Schedule ${saved.name} created.`)
    emit('saved', saved)
    emit('close')
  } catch (err) {
    error.value = err instanceof Error ? err.message : String(err)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <BaseModal
    :open="open"
    :title="isEditing ? `Edit schedule: ${schedule?.name}` : 'Create cron schedule'"
    max-width="max-w-xl"
    @close="emit('close')"
  >
    <form class="flex flex-col gap-3" @submit.prevent="submit">
      <div v-if="error" role="alert" class="alert alert-error alert-soft text-xs">{{ error }}</div>

      <div class="grid grid-cols-1 sm:grid-cols-2 gap-3">
        <fieldset class="fieldset">
          <legend class="fieldset-legend">Schedule name</legend>
          <input
            v-model="name"
            class="input input-sm w-full font-mono"
            type="text"
            placeholder="daily-billing"
            :disabled="isEditing"
            required
          >
        </fieldset>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">Target queue</legend>
          <select v-model="queueName" class="select select-sm w-full font-mono" required>
            <option v-for="queue in queues" :key="queue" :value="queue">{{ queue }}</option>
          </select>
        </fieldset>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">Cron or @every expression</legend>
          <input
            v-model="cronExpression"
            class="input input-sm w-full font-mono"
            type="text"
            placeholder="*/5 * * * * or @every 30s"
            required
          >
        </fieldset>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">Timezone</legend>
          <input v-model="timezone" class="input input-sm w-full font-mono" type="text" placeholder="UTC" required>
        </fieldset>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">HTTP method</legend>
          <select v-model="method" class="select select-sm w-full">
            <option value="POST">POST</option>
            <option value="GET">GET</option>
            <option value="PUT">PUT</option>
            <option value="PATCH">PATCH</option>
          </select>
        </fieldset>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">Priority (-100 to 100)</legend>
          <input v-model.number="priority" class="input input-sm w-full font-mono" type="number" min="-100" max="100">
        </fieldset>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">Request timeout (seconds)</legend>
          <input v-model.number="timeoutSeconds" class="input input-sm w-full font-mono" type="number" min="1" max="600">
        </fieldset>
        <fieldset class="fieldset sm:col-span-2">
          <legend class="fieldset-legend">Destination URL</legend>
          <input
            v-model="url"
            class="input input-sm w-full font-mono"
            type="url"
            required
            placeholder="https://api.example.com/cron/billing"
          >
        </fieldset>
        <fieldset class="fieldset sm:col-span-2">
          <legend class="fieldset-legend">JSON payload (optional)</legend>
          <textarea v-model="body" class="textarea textarea-sm w-full font-mono" rows="3" />
        </fieldset>
      </div>

      <div class="modal-action mt-1">
        <button class="btn btn-ghost btn-sm" type="button" @click="emit('close')">Cancel</button>
        <button class="btn btn-primary btn-sm" type="submit" :disabled="saving">
          {{ saving ? 'Saving…' : isEditing ? 'Save schedule' : 'Create schedule' }}
        </button>
      </div>
    </form>
  </BaseModal>
</template>
