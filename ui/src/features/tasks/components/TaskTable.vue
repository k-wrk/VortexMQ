<script setup lang="ts">
import type { Task } from '../../../services/apiTypes'
import { formatRelative, formatClock } from '../../../utils/format'
import { taskStateLabel, taskStateTone } from '../../../utils/queueModel'
import StatusBadge from '../../../components/StatusBadge.vue'

withDefaults(defineProps<{ tasks: Task[]; emptyText?: string }>(), {
  emptyText: 'No tasks match the current filter.'
})

const emit = defineEmits<{
  (e: 'inspect', taskName: string): void
  (e: 'run', taskName: string): void
  (e: 'replay', taskName: string): void
  (e: 'cancel', taskName: string): void
}>()

function nextAttemptLabel(task: Task): string {
  if (task.state === 'SCHEDULED') return formatRelative(task.scheduleTimeMs)
  if (task.completedAtMs) return formatRelative(task.completedAtMs)
  if (task.lastAttemptAtMs) return formatClock(task.lastAttemptAtMs)
  return '—'
}
</script>

<template>
  <div class="overflow-x-auto">
    <table class="table table-sm">
      <thead>
        <tr>
          <th>Task</th>
          <th>State</th>
          <th>Destination</th>
          <th>Priority</th>
          <th>Attempts</th>
          <th>Next attempt</th>
          <th class="text-right">Actions</th>
        </tr>
      </thead>
      <tbody>
        <tr v-if="!tasks.length">
          <td colspan="7" class="text-center py-8 text-base-content/50">{{ emptyText }}</td>
        </tr>
        <tr
          v-for="task in tasks"
          :key="task.id"
          class="hover:bg-base-200 cursor-pointer"
          @click="emit('inspect', task.taskName)"
        >
          <td class="font-mono font-semibold truncate-cell" :title="task.taskName">{{ task.taskName }}</td>
          <td class="whitespace-nowrap">
            <StatusBadge :label="taskStateLabel(task.state)" :tone="taskStateTone(task.state)" />
          </td>
          <td class="font-mono truncate-cell" :title="task.httpRequest.url">
            <span class="text-base-content/50">{{ task.httpRequest.method }}</span> {{ task.httpRequest.url }}
          </td>
          <td class="font-mono tabular-nums">{{ task.priority }}</td>
          <td class="font-mono tabular-nums" :title="`${task.totalExecutionCount} total executions`">
            {{ task.attemptCount }}
          </td>
          <td class="font-mono text-base-content/60 text-xs whitespace-nowrap">{{ nextAttemptLabel(task) }}</td>
          <td class="whitespace-nowrap text-right" @click.stop>
            <div class="inline-flex items-center gap-1">
              <button class="btn btn-outline btn-xs" type="button" @click="emit('inspect', task.taskName)">Inspect</button>
              <button
                v-if="task.state === 'SCHEDULED'"
                class="btn btn-outline btn-xs"
                type="button"
                @click="emit('run', task.taskName)"
              >
                Run
              </button>
              <button
                v-if="task.state === 'DEAD_LETTER' || task.state === 'CANCELED'"
                class="btn btn-outline btn-xs"
                type="button"
                @click="emit('replay', task.taskName)"
              >
                Replay
              </button>
              <button
                v-if="task.state === 'SCHEDULED'"
                class="btn btn-soft btn-error btn-xs"
                type="button"
                @click="emit('cancel', task.taskName)"
              >
                Cancel
              </button>
            </div>
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
