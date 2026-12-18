<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from './stores/useAuthStore'
import { useDashboardStore } from './stores/useDashboardStore'
import { useEventsStore } from './stores/useEventsStore'
import { useDashboardPolling } from './composables/useDashboardPolling'
import { useEventStream } from './composables/useEventStream'
import AuthModal from './features/auth/views/AuthModal.vue'
import ActivityFeed from './features/overview/components/ActivityFeed.vue'
import ToastHost from './components/ToastHost.vue'

type Theme = 'light' | 'dark'

interface NavItem {
  id: string
  label: string
  path: string
  icon: string
}

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const dashboard = useDashboardStore()
const events = useEventsStore()

onMounted(() => {
  void auth.init()
})

useDashboardPolling(2000)
useEventStream()

const activityOpen = ref(false)
const sidebarCollapsed = ref(localStorage.getItem('vortexmq-sidebar') === 'collapsed')

const navGroups: { title: string; items: NavItem[] }[] = [
  {
    title: 'Monitor',
    items: [
      {
        id: 'overview',
        label: 'Overview',
        path: '/overview',
        icon: 'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z'
      }
    ]
  },
  {
    title: 'Manage',
    items: [
      {
        id: 'queues',
        label: 'Queues',
        path: '/queues',
        icon: 'M12 2 2 7l10 5 10-5-10-5zM2 12l10 5 10-5M2 17l10 5 10-5'
      },
      {
        id: 'tasks',
        label: 'Tasks',
        path: '/tasks',
        icon: 'M8 6h13M8 12h13M8 18h13M3 6h.01M3 12h.01M3 18h.01'
      },
      {
        id: 'failures',
        label: 'Failures',
        path: '/failures',
        icon: 'M12 9v4M12 17h.01M10.29 3.86 1.82 18a2 2 0 0 0 1.71 3h16.94a2 2 0 0 0 1.71-3L13.71 3.86a2 2 0 0 0-3.42 0z'
      },
      {
        id: 'schedules',
        label: 'Schedules',
        path: '/schedules',
        icon: 'M12 22a10 10 0 1 0 0-20 10 10 0 0 0 0 20zM12 6v6l4 2'
      }
    ]
  },
  {
    title: 'System',
    items: [
      {
        id: 'access',
        label: 'Access',
        path: '/access',
        icon: 'M21 2l-2 2m-7.61 7.61a5.5 5.5 0 1 1-7.778 7.778 5.5 5.5 0 0 1 7.777-7.777zm0 0L15.5 7.5m0 0l3 3L22 7l-3-3m-3.5 3.5L19 4'
      },
      {
        id: 'system',
        label: 'System',
        path: '/system',
        icon: 'M22 12h-4l-3 9L9 3l-3 9H2'
      }
    ]
  }
]

const routeMeta = computed(() => ({
  title: String(route.meta.title || 'VortexMQ'),
  subtitle: String(route.meta.subtitle || '')
}))

function isActive(path: string): boolean {
  if (path === '/overview') return route.path === '/overview'
  return route.path === path || route.path.startsWith(`${path}/`)
}

function toggleSidebar() {
  sidebarCollapsed.value = !sidebarCollapsed.value
  localStorage.setItem('vortexmq-sidebar', sidebarCollapsed.value ? 'collapsed' : 'expanded')
}

function resolveInitialTheme(): Theme {
  const saved = localStorage.getItem('vortexmq-theme')
  if (saved === 'light' || saved === 'dark') return saved
  return window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'
}

const theme = ref<Theme>(resolveInitialTheme())

function applyTheme(next: Theme) {
  document.documentElement.setAttribute('data-theme', next)
}

applyTheme(theme.value)

function toggleTheme() {
  theme.value = theme.value === 'dark' ? 'light' : 'dark'
  applyTheme(theme.value)
  localStorage.setItem('vortexmq-theme', theme.value)
}

async function signOut() {
  await auth.logout()
  events.reset()
}
</script>

<template>
  <div class="min-h-screen flex flex-col">
    <div class="flex-1 flex min-h-0">
      <aside
        class="bg-base-100 border-r border-base-300 hidden lg:flex flex-col shrink-0 transition-[width] duration-200"
        :class="sidebarCollapsed ? 'w-16' : 'w-56'"
      >
        <div
          class="flex items-center border-b border-base-300"
          :class="sidebarCollapsed ? 'justify-center px-2 py-3.5' : 'justify-between px-4 py-3.5'"
        >
          <div v-if="!sidebarCollapsed" class="flex items-center gap-2 min-w-0">
            <img src="/logo.svg" alt="VortexMQ" class="w-6 h-6 rounded-md shrink-0">
            <span class="font-bold text-sm tracking-tight">VortexMQ</span>
            <span v-if="auth.version" class="badge badge-ghost badge-xs font-mono ml-auto">v{{ auth.version }}</span>
          </div>
          <button
            class="btn btn-ghost btn-xs btn-square"
            type="button"
            :title="sidebarCollapsed ? 'Expand sidebar' : 'Collapse sidebar'"
            :aria-label="sidebarCollapsed ? 'Expand sidebar' : 'Collapse sidebar'"
            @click="toggleSidebar"
          >
            <svg
              width="15"
              height="15"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="2"
              :class="sidebarCollapsed ? 'rotate-180' : ''"
            >
              <polyline points="15 18 9 12 15 6" />
            </svg>
          </button>
        </div>

        <ul class="menu menu-sm w-full p-2 gap-0.5 flex-1">
          <template v-for="group in navGroups" :key="group.title">
            <li v-if="!sidebarCollapsed" class="menu-title text-[10px] uppercase tracking-wider mt-2 first:mt-0">
              {{ group.title }}
            </li>
            <li v-for="item in group.items" :key="item.id" class="relative">
              <button
                type="button"
                :class="{ 'menu-active': isActive(item.path) }"
                :title="sidebarCollapsed ? item.label : undefined"
                @click="router.push(item.path)"
              >
                <svg
                  width="15"
                  height="15"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  stroke-width="2"
                  stroke-linecap="round"
                  stroke-linejoin="round"
                  class="shrink-0"
                >
                  <path :d="item.icon" />
                </svg>
                <template v-if="!sidebarCollapsed">
                  <span class="flex-1 text-left">{{ item.label }}</span>
                  <span
                    v-if="item.id === 'failures' && dashboard.failedTotal > 0"
                    class="badge badge-error badge-xs font-mono"
                  >
                    {{ dashboard.failedTotal }}
                  </span>
                </template>
                <span
                  v-else-if="item.id === 'failures' && dashboard.failedTotal > 0"
                  class="absolute top-1 right-1 size-1.5 rounded-full bg-error"
                />
              </button>
            </li>
          </template>
        </ul>

        <ul class="menu menu-sm w-full p-2 border-t border-base-300 gap-0.5">
          <li>
            <a href="/docs" target="_blank" rel="noopener" :title="sidebarCollapsed ? 'Swagger UI' : undefined">
              <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" class="shrink-0">
                <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z" />
                <polyline points="14 2 14 8 20 8" />
                <line x1="8" y1="13" x2="16" y2="13" />
                <line x1="8" y1="17" x2="13" y2="17" />
              </svg>
              <span v-if="!sidebarCollapsed">Swagger UI</span>
            </a>
          </li>
          <li v-if="auth.authEnabled && auth.authenticated">
            <button type="button" class="text-error" :title="sidebarCollapsed ? 'Sign out' : undefined" @click="signOut">
              <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" class="shrink-0">
                <path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4" />
                <polyline points="16 17 21 12 16 7" />
                <line x1="21" y1="12" x2="9" y2="12" />
              </svg>
              <span v-if="!sidebarCollapsed">Sign out</span>
            </button>
          </li>
        </ul>
      </aside>

      <main class="flex-1 min-w-0">
        <header class="bg-base-100 border-b border-base-300 px-6 py-4 flex items-center justify-between gap-3">
          <div class="min-w-0">
            <h1 class="text-lg font-bold leading-tight">{{ routeMeta.title }}</h1>
            <p class="text-xs text-base-content/60">{{ routeMeta.subtitle }}</p>
          </div>
          <div class="flex items-center gap-2 shrink-0">
            <button class="btn btn-outline btn-sm" type="button" @click="activityOpen = true">
              <span class="status" :class="events.connected ? 'status-success' : 'status-warning'" />
              Live activity
            </button>
            <button
              class="btn btn-outline btn-sm btn-square"
              type="button"
              :title="theme === 'dark' ? 'Switch to light mode' : 'Switch to dark mode'"
              :aria-label="theme === 'dark' ? 'Switch to light mode' : 'Switch to dark mode'"
              @click="toggleTheme"
            >
              <svg v-if="theme === 'dark'" width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round">
                <circle cx="12" cy="12" r="5" />
                <path d="M12 1v2M12 21v2M4.22 4.22l1.42 1.42M18.36 18.36l1.42 1.42M1 12h2M21 12h2M4.22 19.78l1.42-1.42M18.36 5.64l1.42-1.42" />
              </svg>
              <svg v-else width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                <path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z" />
              </svg>
            </button>
          </div>
        </header>

        <div class="p-6 max-w-7xl mx-auto">
          <div v-if="!auth.initialized" class="flex flex-col gap-4" aria-busy="true">
            <div class="skeleton h-24 w-full" />
            <div class="skeleton h-64 w-full" />
          </div>

          <div v-else-if="!auth.canConnect" class="card bg-base-100 border border-base-300">
            <div class="card-body items-center text-center py-12 gap-3">
              <p class="text-sm text-base-content/70">Sign in to open the VortexMQ Control Plane.</p>
              <button class="btn btn-primary btn-sm" type="button" @click="auth.openModal()">Sign in</button>
            </div>
          </div>

          <router-view v-else />
        </div>
      </main>
    </div>

    <div v-if="activityOpen" class="fixed inset-0 z-50 flex justify-end">
      <div class="absolute inset-0 bg-black/40" @click="activityOpen = false" />
      <aside class="relative w-full max-w-md h-full bg-base-100 border-l border-base-300 shadow-2xl flex flex-col">
        <div class="flex items-center justify-between px-4 py-3 border-b border-base-300">
          <div class="flex items-center gap-2">
            <h2 class="font-semibold text-sm">Recent activity</h2>
            <span class="status" :class="events.connected ? 'status-success' : 'status-warning'" />
          </div>
          <button class="btn btn-ghost btn-sm" type="button" @click="activityOpen = false">Close</button>
        </div>
        <div class="flex-1 overflow-y-auto">
          <ActivityFeed :events="events.events" :show-header="false" />
        </div>
      </aside>
    </div>

    <AuthModal />
    <ToastHost />
  </div>
</template>
