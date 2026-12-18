<script setup lang="ts">
import { ref, watch } from 'vue'
import BaseModal from '../../../components/BaseModal.vue'
import { useAuthStore } from '../../../stores/useAuthStore'

const auth = useAuthStore()

const mode = ref<'superadmin' | 'apikey'>('superadmin')
const email = ref('')
const password = ref('')
const apiKey = ref('')
const error = ref<string | null>(null)
const submitting = ref(false)

watch(
  () => auth.authModalOpen,
  open => {
    if (!open) return
    error.value = null
    password.value = ''
    apiKey.value = ''
    if (auth.status && !auth.status.dashboardLoginEnabled) mode.value = 'apikey'
  }
)

async function submit() {
  if (submitting.value) return
  error.value = null
  submitting.value = true
  try {
    if (mode.value === 'superadmin') {
      await auth.login(email.value.trim(), password.value)
    } else {
      await auth.loginWithKey(apiKey.value.trim())
    }
    password.value = ''
    apiKey.value = ''
  } catch (err) {
    error.value = err instanceof Error ? err.message : String(err)
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <BaseModal
    :open="auth.authModalOpen"
    title="Sign in to VortexMQ"
    max-width="max-w-sm"
    @close="auth.authModalOpen = false"
  >
    <div role="tablist" class="tabs tabs-border mb-4">
      <button
        role="tab"
        class="tab tab-sm"
        :class="{ 'tab-active': mode === 'superadmin' }"
        type="button"
        @click="mode = 'superadmin'"
      >
        Superadmin
      </button>
      <button
        role="tab"
        class="tab tab-sm"
        :class="{ 'tab-active': mode === 'apikey' }"
        type="button"
        @click="mode = 'apikey'"
      >
        API key
      </button>
    </div>

    <form class="flex flex-col gap-3" @submit.prevent="submit">
      <template v-if="mode === 'superadmin'">
        <p v-if="auth.status && !auth.status.dashboardLoginEnabled" class="text-xs text-base-content/60">
          Superadmin login is not configured on this instance. Use an API key instead.
        </p>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">Email</legend>
          <input
            v-model="email"
            class="input input-sm w-full"
            type="email"
            placeholder="admin@vortexmq.local"
            autocomplete="username"
          >
        </fieldset>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">Password</legend>
          <input
            v-model="password"
            class="input input-sm w-full"
            type="password"
            placeholder="Enter superadmin password"
            autocomplete="current-password"
          >
        </fieldset>
      </template>
      <template v-else>
        <fieldset class="fieldset">
          <legend class="fieldset-legend">API key</legend>
          <input
            v-model="apiKey"
            class="input input-sm w-full font-mono"
            type="password"
            placeholder="vmq_live_… or static key"
            autocomplete="off"
          >
        </fieldset>
      </template>

      <div v-if="error" role="alert" class="text-error text-xs">{{ error }}</div>

      <button class="btn btn-primary btn-sm w-full mt-1" type="submit" :disabled="submitting">
        {{ submitting ? 'Signing in…' : 'Sign in' }}
      </button>
    </form>
  </BaseModal>
</template>
