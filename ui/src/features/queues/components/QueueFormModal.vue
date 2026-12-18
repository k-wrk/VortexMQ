<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import BaseModal from '../../../components/BaseModal.vue'
import { useToastStore } from '../../../stores/useToastStore'
import { createQueue, updateQueue } from '../../../services/dashboardService'
import type { QueueResponse } from '../../../services/apiTypes'
import { formatDuration } from '../../../utils/format'
import {
  defaultQueueForm,
  formBackoffPreview,
  formToCreateRequest,
  formToUpdateRequest,
  queueToForm,
  type QueueFormValues
} from '../../../utils/queueForm'

const props = defineProps<{
  open: boolean
  queue?: QueueResponse | null
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'saved', queue: QueueResponse): void
}>()

const toast = useToastStore()
const values = ref<QueueFormValues>(defaultQueueForm())
const error = ref<string | null>(null)
const saving = ref(false)

const isEditing = computed(() => Boolean(props.queue))

const preview = computed(() => formBackoffPreview(values.value))

watch(
  () => [props.open, props.queue?.queue.name] as const,
  ([open]) => {
    if (!open) return
    error.value = null
    values.value = props.queue ? queueToForm(props.queue.queue) : defaultQueueForm()
  },
  { immediate: true }
)

async function submit() {
  if (saving.value) return
  error.value = null
  saving.value = true
  try {
    const saved = props.queue
      ? await updateQueue(values.value.name.trim(), formToUpdateRequest(values.value))
      : await createQueue(formToCreateRequest(values.value))
    toast.success(props.queue ? `Queue ${saved.queue.name} updated.` : `Queue ${saved.queue.name} created.`)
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
    :title="isEditing ? `Edit queue: ${queue?.queue.name}` : 'Create queue'"
    max-width="max-w-2xl"
    @close="emit('close')"
  >
    <form class="flex flex-col gap-4" @submit.prevent="submit">
      <div v-if="error" role="alert" class="alert alert-error alert-soft text-xs">{{ error }}</div>

      <section class="flex flex-col gap-3">
        <h4 class="text-xs font-semibold uppercase tracking-wide text-base-content/50">Delivery</h4>
        <div class="grid grid-cols-1 sm:grid-cols-2 gap-3">
          <fieldset v-if="!isEditing" class="fieldset sm:col-span-2">
            <legend class="fieldset-legend">Queue name</legend>
            <input v-model="values.name" class="input input-sm w-full font-mono" type="text" placeholder="payments-push" required>
          </fieldset>
          <fieldset class="fieldset">
            <legend class="fieldset-legend">Rate limit — requests per second</legend>
            <input v-model.number="values.maxDispatchesPerSecond" class="input input-sm w-full font-mono" type="number" step="0.5" min="0.1" required>
          </fieldset>
          <fieldset class="fieldset">
            <legend class="fieldset-legend">Burst allowance</legend>
            <input v-model.number="values.maxBurstSize" class="input input-sm w-full font-mono" type="number" min="1" required>
            <p class="text-[11px] text-base-content/50 mt-1">How many requests can go out at once after an idle period.</p>
          </fieldset>
          <fieldset class="fieldset">
            <legend class="fieldset-legend">Max concurrent requests</legend>
            <input v-model.number="values.maxConcurrentDispatches" class="input input-sm w-full font-mono" type="number" min="1" required>
          </fieldset>
        </div>
      </section>

      <section class="flex flex-col gap-3">
        <h4 class="text-xs font-semibold uppercase tracking-wide text-base-content/50">Retries</h4>
        <div class="grid grid-cols-1 sm:grid-cols-2 gap-3">
          <fieldset class="fieldset">
            <legend class="fieldset-legend">Max attempts</legend>
            <input v-model.number="values.maxAttempts" class="input input-sm w-full font-mono" type="number" min="-1" required>
            <p class="text-[11px] text-base-content/50 mt-1">-1 means unlimited attempts.</p>
          </fieldset>
          <fieldset class="fieldset">
            <legend class="fieldset-legend">First retry delay (seconds)</legend>
            <input v-model.number="values.minBackoffSeconds" class="input input-sm w-full font-mono" type="number" step="0.1" min="0.05" required>
          </fieldset>
          <fieldset class="fieldset">
            <legend class="fieldset-legend">Max retry delay (seconds)</legend>
            <input v-model.number="values.maxBackoffSeconds" class="input input-sm w-full font-mono" type="number" step="0.1" min="0.05" required>
          </fieldset>
          <fieldset class="fieldset">
            <legend class="fieldset-legend">Retry delay growth</legend>
            <input v-model.number="values.maxDoublings" class="input input-sm w-full font-mono" type="number" min="0" required>
            <p class="text-[11px] text-base-content/50 mt-1">How many times the delay doubles before growing steadily.</p>
          </fieldset>
          <fieldset class="fieldset sm:col-span-2">
            <legend class="fieldset-legend">Don't retry on these status codes</legend>
            <input v-model="values.nonRetryableStatusCodes" class="input input-sm w-full font-mono" type="text" placeholder="400, 404, 422">
          </fieldset>
        </div>
        <div class="bg-base-200 border border-base-300 rounded-box p-3">
          <p class="text-xs font-semibold mb-1.5">Retry schedule preview</p>
          <div v-if="preview.length" class="flex flex-wrap gap-x-4 gap-y-1 font-mono text-[11px] text-base-content/70">
            <span v-for="step in preview" :key="step.retryIndex">
              attempt {{ step.attemptNumber }} → +{{ formatDuration(step.baseDelayMs) }}
            </span>
          </div>
          <p v-else class="text-[11px] text-base-content/50">No retries — max attempts is 1.</p>
        </div>
      </section>

      <section class="flex flex-col gap-3">
        <h4 class="text-xs font-semibold uppercase tracking-wide text-base-content/50">Failure handling</h4>
        <div class="grid grid-cols-1 sm:grid-cols-2 gap-3">
          <fieldset class="fieldset">
            <legend class="fieldset-legend">Pause deliveries after N consecutive failures</legend>
            <input v-model.number="values.failureThreshold" class="input input-sm w-full font-mono" type="number" min="1" required>
          </fieldset>
          <fieldset class="fieldset">
            <legend class="fieldset-legend">Resume deliveries after (seconds)</legend>
            <input v-model.number="values.openDurationSeconds" class="input input-sm w-full font-mono" type="number" step="0.5" min="0.5" required>
          </fieldset>
          <fieldset class="fieldset sm:col-span-2">
            <legend class="fieldset-legend">Alert webhook for failed tasks (optional)</legend>
            <input v-model="values.dlqWebhookUrl" class="input input-sm w-full font-mono" type="url" placeholder="https://ops.example.com/vortex-dlq">
          </fieldset>
        </div>
      </section>

      <section class="flex flex-col gap-3">
        <h4 class="text-xs font-semibold uppercase tracking-wide text-base-content/50">Security &amp; duplicate protection</h4>
        <div class="grid grid-cols-1 sm:grid-cols-2 gap-3">
          <fieldset class="fieldset">
            <legend class="fieldset-legend">Request signing secret (optional)</legend>
            <input v-model="values.hmacSecret" class="input input-sm w-full font-mono" type="text" placeholder="HMAC-SHA256 secret">
          </fieldset>
          <fieldset class="fieldset">
            <legend class="fieldset-legend">Bearer token for destination (optional)</legend>
            <input v-model="values.bearerToken" class="input input-sm w-full font-mono" type="text" placeholder="Bearer token">
          </fieldset>
          <fieldset class="fieldset">
            <legend class="fieldset-legend">Duplicate-protection window (seconds)</legend>
            <input v-model.number="values.tombstoneProtectionSeconds" class="input input-sm w-full font-mono" type="number" min="0" required>
            <p class="text-[11px] text-base-content/50 mt-1">How long a task ID is blocked from being sent again.</p>
          </fieldset>
        </div>
      </section>

      <div class="modal-action mt-1">
        <button class="btn btn-ghost btn-sm" type="button" @click="emit('close')">Cancel</button>
        <button class="btn btn-primary btn-sm" type="submit" :disabled="saving">
          {{ saving ? 'Saving…' : 'Save queue' }}
        </button>
      </div>
    </form>
  </BaseModal>
</template>
