<script setup lang="ts">
import type { TaskDetailResponse } from '../../../services/apiTypes'
import { formatDateTime, formatDuration, formatClock } from '../../../utils/format'
import { attemptOutcomeLabel, attemptOutcomeTone, taskStateLabel, taskStateTone } from '../../../utils/queueModel'
import StatusBadge from '../../../components/StatusBadge.vue'

defineProps<{
  open: boolean
  detail: TaskDetailResponse | null
}>()

const emit = defineEmits<{
  (e: 'close'): void
}>()
</script>

<template>
  <div v-if="open && detail" class="fixed inset-0 z-50 flex justify-end">
    <div class="absolute inset-0 bg-black/40" @click="emit('close')" />
    <aside class="relative w-full max-w-xl h-full bg-base-100 border-l border-base-300 shadow-2xl flex flex-col">
      <div class="flex items-center justify-between px-5 py-4 border-b border-base-300">
        <div class="min-w-0">
          <h3 class="font-mono font-bold text-sm truncate">{{ detail.task.taskName }}</h3>
          <p class="text-xs text-base-content/60 truncate">
            {{ detail.task.queueName }} · {{ detail.task.httpRequest.method }} {{ detail.task.httpRequest.url }}
          </p>
        </div>
        <button class="btn btn-ghost btn-sm" type="button" @click="emit('close')">Close</button>
      </div>

      <div class="p-5 overflow-y-auto flex-1 flex flex-col gap-4">
        <div class="flex flex-wrap items-center gap-2">
          <StatusBadge :label="taskStateLabel(detail.task.state)" :tone="taskStateTone(detail.task.state)" />
          <span class="badge badge-ghost badge-xs font-mono">Priority {{ detail.task.priority }}</span>
          <span class="badge badge-ghost badge-xs font-mono">
            Attempts {{ detail.task.attemptCount }} ({{ detail.task.totalExecutionCount }} total)
          </span>
        </div>

        <div class="grid grid-cols-2 gap-3 bg-base-200 border border-base-300 rounded-box p-3 text-xs">
          <div>
            <div class="text-[10px] uppercase text-base-content/50">Trace ID</div>
            <div class="font-mono font-semibold break-all">{{ detail.task.traceparent }}</div>
          </div>
          <div>
            <div class="text-[10px] uppercase text-base-content/50">Created</div>
            <div class="font-mono font-semibold">{{ formatDateTime(detail.task.createdAtMs) }}</div>
          </div>
          <div>
            <div class="text-[10px] uppercase text-base-content/50">Last status</div>
            <div class="font-mono font-semibold">{{ detail.task.lastStatusCode ?? '—' }}</div>
          </div>
          <div>
            <div class="text-[10px] uppercase text-base-content/50">Next attempt / Completed</div>
            <div class="font-mono font-semibold">
              {{ formatDateTime(detail.task.completedAtMs || detail.task.scheduleTimeMs) }}
            </div>
          </div>
        </div>

        <div
          v-if="detail.task.lastErrorMessage"
          role="alert"
          class="alert alert-error alert-soft text-xs font-mono break-all"
        >
          {{ detail.task.lastErrorMessage }}
        </div>

        <div>
          <div class="text-xs font-semibold mb-1.5">Payload</div>
          <pre class="bg-base-200 border border-base-300 rounded-box p-3 text-xs font-mono overflow-x-auto">{{ detail.task.httpRequest.body || '(empty body)' }}</pre>
        </div>

        <div>
          <div class="text-xs font-semibold mb-2">Attempt history ({{ detail.attempts.length }})</div>
          <div class="flex flex-col gap-2">
            <div
              v-if="!detail.attempts.length"
              class="text-center py-4 text-xs text-base-content/50"
            >
              No delivery attempts recorded yet.
            </div>
            <div
              v-for="attempt in detail.attempts"
              :key="attempt.id"
              class="bg-base-200/70 border border-base-300 rounded-box p-3 flex flex-col gap-1.5 text-xs"
            >
              <div class="flex items-center justify-between gap-2">
                <span class="font-mono font-semibold">
                  Attempt #{{ attempt.attemptNumber }} · HTTP {{ attempt.statusCode ?? 'ERR' }}
                </span>
                <span class="font-mono text-base-content/50 whitespace-nowrap">
                  {{ formatDuration(attempt.durationMs) }} · {{ formatClock(attempt.startedAtMs) }}
                </span>
              </div>
              <div class="flex items-center gap-2">
                <StatusBadge
                  :label="attemptOutcomeLabel(attempt.outcome)"
                  :tone="attemptOutcomeTone(attempt.outcome)"
                />
                <span class="font-mono text-base-content/60 truncate">{{ attempt.traceparent || '' }}</span>
              </div>
              <div
                v-if="attempt.errorMessage"
                class="font-mono text-[11px] text-error break-all"
              >
                {{ attempt.errorMessage }}
              </div>
            </div>
          </div>
        </div>
      </div>
    </aside>
  </div>
</template>
