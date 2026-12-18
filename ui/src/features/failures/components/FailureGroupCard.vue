<script setup lang="ts">
import { computed, ref } from 'vue'
import type { FailureGroupModel } from '../../../utils/queueModel'
import { formatRelative } from '../../../utils/format'

const props = defineProps<{
  group: FailureGroupModel
  maxAttempts?: number
}>()

const emit = defineEmits<{
  (e: 'retry', groupId: string): void
}>()

const expanded = ref(false)

const visibleTasks = computed(() => (expanded.value ? props.group.tasks : props.group.tasks.slice(0, 3)))
const hiddenCount = computed(() => props.group.tasks.length - visibleTasks.value.length)

function attemptLabel(attempts: number): string {
  return props.maxAttempts ? `attempt ${attempts} of ${props.maxAttempts}` : `${attempts} attempts`
}
</script>

<template>
  <article class="card bg-base-100 border border-base-300">
    <div class="card-body p-4 gap-3">
      <div class="flex items-start justify-between gap-3">
        <div class="min-w-0">
          <div class="flex flex-wrap items-center gap-2">
            <span class="badge badge-error badge-soft badge-sm font-mono">{{ group.errorLabel }}</span>
            <span class="font-mono text-sm font-semibold break-all">{{ group.method }} {{ group.url }}</span>
          </div>
          <p class="text-xs text-base-content/60 mt-1">
            {{ group.tasks.length }} tasks gave up · queue {{ group.queue }} · last seen {{ formatRelative(group.lastSeenMs) }}
          </p>
        </div>
        <button class="btn btn-outline btn-sm shrink-0" type="button" @click="emit('retry', group.id)">
          Retry all {{ group.tasks.length }}
        </button>
      </div>

      <div class="divide-y divide-base-300 border border-base-300 rounded-box">
        <div
          v-for="task in visibleTasks"
          :key="task.taskName"
          class="flex flex-wrap items-center gap-x-3 gap-y-1 px-3 py-2 text-xs"
        >
          <span class="font-mono font-semibold">{{ task.taskName }}</span>
          <span class="text-base-content/60">{{ attemptLabel(task.attemptCount) }}</span>
          <span class="text-base-content/60">gave up {{ formatRelative(task.completedAtMs ?? task.lastAttemptAtMs ?? task.createdAtMs) }}</span>
          <span class="text-base-content/50 ml-auto truncate max-w-md" :title="task.lastErrorMessage || ''">
            {{ task.lastErrorMessage }}
          </span>
        </div>
      </div>

      <button
        v-if="hiddenCount > 0 || expanded"
        class="btn btn-ghost btn-xs w-fit"
        type="button"
        @click="expanded = !expanded"
      >
        {{ expanded ? 'Show fewer' : `Show all ${group.tasks.length} tasks` }}
      </button>
    </div>
  </article>
</template>
