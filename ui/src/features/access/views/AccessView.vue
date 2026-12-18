<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useToastStore } from '../../../stores/useToastStore'
import { useAuthStore } from '../../../stores/useAuthStore'
import { createApiKey, fetchApiKeys, revokeApiKey } from '../../../services/accessService'
import type { ManagedApiKey } from '../../../services/apiTypes'
import { formatDateTime } from '../../../utils/format'
import ConfirmDialog from '../../../components/ConfirmDialog.vue'

const ALL_SCOPES = [
  { id: 'tasks:write', label: 'Send tasks', hint: 'Create tasks and run or replay them' },
  { id: 'queues:read', label: 'Read queues', hint: 'View queues, tasks, failures and schedules' },
  { id: 'queues:write', label: 'Manage queues', hint: 'Create, edit, pause, purge and delete queues' },
  { id: 'schedules:write', label: 'Manage schedules', hint: 'Create, edit, trigger and delete schedules' },
  { id: 'admin', label: 'Full admin', hint: 'Everything, including API key management' }
]

const DEFAULT_SCOPES = ['tasks:write', 'queues:read', 'schedules:write']

const toast = useToastStore()
const auth = useAuthStore()

const keys = ref<ManagedApiKey[]>([])
const staticKeysCount = ref(0)
const loading = ref(false)
const name = ref('')
const scopes = ref<string[]>([...DEFAULT_SCOPES])
const newSecret = ref<string | null>(null)
const creating = ref(false)
const pendingRevoke = ref<ManagedApiKey | null>(null)

async function loadKeys(showLoading = false) {
  if (!auth.canConnect) return
  if (showLoading) loading.value = true
  try {
    const res = await fetchApiKeys()
    keys.value = res.keys || []
    staticKeysCount.value = res.staticKeysCount || 0
  } catch (error) {
    if (showLoading) toast.error(error instanceof Error ? error.message : String(error))
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  void loadKeys(true)
})

function toggleScope(id: string) {
  if (scopes.value.includes(id)) scopes.value = scopes.value.filter(scope => scope !== id)
  else scopes.value = [...scopes.value, id]
}

async function submit() {
  if (creating.value) return
  creating.value = true
  try {
    const res = await createApiKey(name.value.trim(), scopes.value)
    newSecret.value = res.secretKey
    name.value = ''
    toast.success('API key issued.')
    await loadKeys()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  } finally {
    creating.value = false
  }
}

async function copySecret() {
  if (!newSecret.value) return
  await navigator.clipboard.writeText(newSecret.value).catch(() => undefined)
  toast.success('API key copied to clipboard.')
}

async function confirmRevoke() {
  if (!pendingRevoke.value) return
  try {
    await revokeApiKey(pendingRevoke.value.id)
    toast.success(`API key ${pendingRevoke.value.name} revoked.`)
    pendingRevoke.value = null
    await loadKeys()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : String(error))
  }
}
</script>

<template>
  <div class="flex flex-col gap-4">
    <div class="card bg-base-100 border border-base-300">
      <div class="card-body gap-3">
        <div>
          <h2 class="card-title text-sm">Issue managed API key</h2>
          <p class="text-xs text-base-content/60">
            Scoped <code>vmq_live_*</code> keys stored as SHA-256 hashes in SQLite.
          </p>
        </div>

        <form class="flex flex-col gap-3" @submit.prevent="submit">
          <div class="flex flex-wrap items-center gap-2">
            <input
              v-model="name"
              class="input input-sm flex-1 min-w-60"
              type="text"
              placeholder="e.g. billing-service-prod"
              required
            >
            <button class="btn btn-primary btn-sm" type="submit" :disabled="creating">
              {{ creating ? 'Creating…' : 'Create API key' }}
            </button>
          </div>

          <div class="flex flex-col gap-2">
            <span class="text-xs font-medium text-base-content/70">Permissions</span>
            <div class="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-2">
              <label
                v-for="scope in ALL_SCOPES"
                :key="scope.id"
                class="flex items-start gap-2 rounded-box border border-base-300 p-2.5 cursor-pointer hover:bg-base-200/60"
              >
                <input
                  class="checkbox checkbox-xs mt-0.5"
                  type="checkbox"
                  :checked="scopes.includes(scope.id)"
                  @change="toggleScope(scope.id)"
                >
                <span class="min-w-0">
                  <span class="block text-xs font-medium">{{ scope.label }}</span>
                  <span class="block text-[11px] text-base-content/55">{{ scope.hint }}</span>
                </span>
              </label>
            </div>
          </div>
        </form>

        <div v-if="newSecret" role="alert" class="alert alert-success alert-soft flex-col items-start gap-2">
          <span class="text-xs font-semibold">Copy this secret key now — it will not be shown again:</span>
          <div class="flex items-center gap-2 w-full">
            <code class="bg-base-100 px-3 py-1.5 rounded-field text-xs flex-1 break-all border border-base-300">{{ newSecret }}</code>
            <button class="btn btn-sm" type="button" @click="copySecret">Copy</button>
          </div>
        </div>
      </div>
    </div>

    <div class="card bg-base-100 border border-base-300">
      <div class="card-body p-0">
        <div class="px-4 py-3 border-b border-base-300">
          <h2 class="font-semibold text-sm">Active API keys</h2>
          <p class="text-xs text-base-content/60">
            Static environment keys (VORTEXMQ_API_KEYS): {{ staticKeysCount }}
          </p>
        </div>
        <div class="overflow-x-auto">
          <table class="table table-sm">
            <thead>
              <tr>
                <th>Name</th>
                <th>Prefix</th>
                <th>Permissions</th>
                <th>Created</th>
                <th>Last used</th>
                <th class="text-right">Actions</th>
              </tr>
            </thead>
            <tbody>
              <tr v-if="!keys.length">
                <td colspan="6" class="text-center py-8 text-base-content/50">
                  {{ loading ? 'Loading API keys…' : 'No managed API keys issued yet.' }}
                </td>
              </tr>
              <tr v-for="key in keys" :key="key.id">
                <td class="font-semibold">{{ key.name }}</td>
                <td class="font-mono">{{ key.keyPrefix }}…</td>
                <td class="text-xs text-base-content/70">{{ key.scopes.join(', ') }}</td>
                <td class="font-mono text-base-content/60 whitespace-nowrap">{{ formatDateTime(key.createdAtMs) }}</td>
                <td class="font-mono text-base-content/60 whitespace-nowrap">
                  {{ key.lastUsedAtMs ? formatDateTime(key.lastUsedAtMs) : 'Never' }}
                </td>
                <td class="text-right">
                  <button class="btn btn-soft btn-error btn-xs" type="button" @click="pendingRevoke = key">Revoke</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>

    <ConfirmDialog
      :open="pendingRevoke !== null"
      :title="`Revoke API key ${pendingRevoke?.name}?`"
      description="Any service using this key will immediately receive HTTP 401. This cannot be undone."
      confirm-label="Revoke key"
      tone="danger"
      @confirm="confirmRevoke"
      @cancel="pendingRevoke = null"
    />
  </div>
</template>
