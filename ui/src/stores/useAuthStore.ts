import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import {
  fetchAuthMe,
  fetchAuthStatus,
  loginWithPassword,
  logoutSession,
  setStoredApiKey,
  validateApiKey
} from '../services/authService'
import { setUnauthorizedHandler } from '../services/apiClient'
import type { AuthMeResponse, AuthStatusResponse } from '../services/apiTypes'

export const useAuthStore = defineStore('auth', () => {
  const status = ref<AuthStatusResponse | null>(null)
  const me = ref<AuthMeResponse | null>(null)
  const loading = ref(false)
  const initialized = ref(false)
  const authModalOpen = ref(false)

  const authEnabled = computed(() => status.value?.authEnabled ?? false)
  const demoMode = computed(() => status.value?.demoMode ?? false)
  const version = computed(() => status.value?.version ?? '')
  const authenticated = computed(() => me.value?.authenticated ?? false)
  const usingSession = computed(() => me.value?.authType === 'SESSION')
  const canConnect = computed(() => initialized.value && (!authEnabled.value || authenticated.value))

  setUnauthorizedHandler(() => {
    me.value = null
    if (authEnabled.value) authModalOpen.value = true
  })

  async function init() {
    loading.value = true
    try {
      const [statusRes, meRes] = await Promise.all([fetchAuthStatus(), fetchAuthMe()])
      status.value = statusRes
      me.value = meRes
      authModalOpen.value = statusRes.authEnabled && !meRes.authenticated
    } finally {
      loading.value = false
      initialized.value = true
    }
  }

  async function refreshMe() {
    me.value = await fetchAuthMe()
    if (me.value.authenticated) authModalOpen.value = false
  }

  async function login(email: string, password: string) {
    await loginWithPassword(email, password)
    await refreshMe()
  }

  async function loginWithKey(key: string) {
    me.value = await validateApiKey(key)
    authModalOpen.value = false
  }

  async function logout() {
    await logoutSession().catch(() => undefined)
    setStoredApiKey('')
    await refreshMe().catch(() => undefined)
    if (authEnabled.value) authModalOpen.value = true
  }

  function openModal() {
    authModalOpen.value = true
  }

  function closeModal() {
    authModalOpen.value = false
  }

  return {
    status,
    me,
    loading,
    initialized,
    authModalOpen,
    authEnabled,
    demoMode,
    version,
    authenticated,
    usingSession,
    canConnect,
    init,
    refreshMe,
    login,
    loginWithKey,
    logout,
    openModal,
    closeModal
  }
})
