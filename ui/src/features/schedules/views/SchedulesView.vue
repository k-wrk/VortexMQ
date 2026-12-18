<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useDashboardStore } from '../../../stores/useDashboardStore'
import { useToastStore } from '../../../stores/useToastStore'
import { useAuthStore } from '../../../stores/useAuthStore'
import { deleteSchedule, fetchSchedules, setScheduleState, triggerSchedule } from '../../../services/scheduleService'
import type { Schedule } from '../../../services/apiTypes'
import { formatRelative } from '../../../utils/format'
import ScheduleFormModal from '../views/ScheduleFormModal.vue'
import ConfirmDialog from '../../../components/ConfirmDialog.vue'
import StatusBadge from '../../../components/StatusBadge.vue'

const dashboard = useDashboardStore()
const toast = useToastStore()
const auth = useAuthStore()

const schedules = ref<Schedule[]>([])
const loading = ref(false)
const formOpen = ref(false)
const editing = ref<Schedule | null>(null)
const pendingDelete = ref<string | null>(null)

let timer: number | null = null

const queueNames = computed(() => dashboard.queues.map(queue => queue.name).sort((a, b) => a.localeCompare(b)))

async function loadSchedules(showLoading = false) {
  if (!auth.canConnect) return
  if (showLoading) loading.value = true
  try {
    schedules.value = await fetchSchedules()
  } catch (error) {
    if (showLoading) toast.error(error instanceof Error ? error.message : String(error))
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  void loadSchedules(true)
  timer = window.setInterval(() => {
    if (document.visibilityState === 'visible') void loadSchedules()
  }, 2500)
})

onBeforeUnmount(() => {
  if (timer !== null) window.clearInterval(timer)
})

function openNew() {
  editing.value = null
  formOpen.value = true
}

function openEdit(schedule: Schedule) {
  editing.value = schedule
  formOpen.value = true
}

async function onSaved() {
  await loadSchedules()
}

async function toggleState(schedule: Schedule) {
  try {
    await setScheduleState(schedule.name, schedule.state === 'PAUSED' ? 'ACTIVE' : 'PAUSED')
    toast.success(schedule.state === 'PAUSED' ? `Schedule ${schedule.name} resumed.` : `Schedule ${schedule.name} paused.`)
    await loadSchedules()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

async function triggerNow(schedule: Schedule) {
  try {
    const res = await triggerSchedule(schedule.name)
    toast.success(`Task ${res.task.taskName} created in ${res.task.queueName}.`)
    await loadSchedules()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}

async function confirmDelete() {
  if (!pendingDelete.value) return
  try {
    await deleteSchedule(pendingDelete.value)
    toast.success(`Schedule ${pendingDelete.value} deleted.`)
    pendingDelete.value = null
    await loadSchedules()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}
</script>

<template>
  <div class="flex flex-col gap-4">
    <div class="card bg-base-100 border border-base-300">
      <div class="card-body p-0">
        <div class="flex items-center justify-between px-4 py-3 border-b border-base-300">
          <div>
            <h2 class="font-semibold text-sm">Recurring cron schedules</h2>
            <p class="text-xs text-base-content/60">Cron expressions or @every intervals that enqueue tasks</p>
          </div>
          <button class="btn btn-primary btn-sm" type="button" @click="openNew">+ New Schedule</button>
        </div>

        <div class="overflow-x-auto">
          <table class="table table-sm">
            <thead>
              <tr>
                <th>Schedule</th>
                <th>Queue</th>
                <th>Expression</th>
                <th>State</th>
                <th>Next run</th>
                <th>Destination</th>
                <th class="text-right">Actions</th>
              </tr>
            </thead>
            <tbody>
              <tr v-if="!schedules.length">
                <td colspan="7" class="text-center py-8 text-base-content/50">
                  {{ loading ? 'Loading schedules…' : 'No cron schedules yet. Click + New Schedule to create one.' }}
                </td>
              </tr>
              <tr v-for="schedule in schedules" :key="schedule.name">
                <td class="font-mono font-semibold whitespace-nowrap">{{ schedule.name }}</td>
                <td class="font-mono whitespace-nowrap">{{ schedule.queueName }}</td>
                <td class="font-mono whitespace-nowrap">
                  {{ schedule.cronExpression }}
                  <span class="text-base-content/50">({{ schedule.timezone }})</span>
                </td>
                <td class="whitespace-nowrap">
                  <StatusBadge
                    :label="schedule.state === 'ACTIVE' ? 'Active' : 'Paused'"
                    :tone="schedule.state === 'ACTIVE' ? 'good' : 'warning'"
                  />
                </td>
                <td class="font-mono text-base-content/60 whitespace-nowrap">
                  {{ formatRelative(schedule.nextRunAtMs) }}
                </td>
                <td class="font-mono truncate-cell" :title="schedule.httpRequest.url">
                  <span class="text-base-content/50">{{ schedule.httpRequest.method }}</span> {{ schedule.httpRequest.url }}
                </td>
                <td class="whitespace-nowrap text-right">
                  <div class="inline-flex items-center gap-1">
                    <button class="btn btn-outline btn-xs" type="button" @click="triggerNow(schedule)">Trigger</button>
                    <button class="btn btn-outline btn-xs" type="button" @click="openEdit(schedule)">Edit</button>
                    <button class="btn btn-outline btn-xs" type="button" @click="toggleState(schedule)">
                      {{ schedule.state === 'PAUSED' ? 'Resume' : 'Pause' }}
                    </button>
                    <button class="btn btn-soft btn-error btn-xs" type="button" @click="pendingDelete = schedule.name">
                      Delete
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>

    <ScheduleFormModal
      :open="formOpen"
      :queues="queueNames"
      :schedule="editing"
      @close="formOpen = false"
      @saved="onSaved"
    />

    <ConfirmDialog
      :open="pendingDelete !== null"
      :title="`Delete schedule ${pendingDelete}?`"
      description="This stops the schedule immediately. Tasks already created by it are not affected."
      confirm-label="Delete schedule"
      tone="danger"
      @confirm="confirmDelete"
      @cancel="pendingDelete = null"
    />
  </div>
</template>
