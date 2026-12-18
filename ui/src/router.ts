import { createRouter, createWebHashHistory } from 'vue-router'
import OverviewView from './features/overview/views/OverviewView.vue'
import QueuesView from './features/queues/views/QueuesView.vue'
import QueueDetailView from './features/queues/views/QueueDetailView.vue'
import TasksView from './features/tasks/views/TasksView.vue'
import FailuresView from './features/failures/views/FailuresView.vue'
import SchedulesView from './features/schedules/views/SchedulesView.vue'
import AccessView from './features/access/views/AccessView.vue'
import SystemView from './features/system/views/SystemView.vue'

export const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: '/', redirect: '/overview' },
    {
      path: '/overview',
      component: OverviewView,
      meta: { title: 'Overview', subtitle: 'Everything that needs attention right now.' }
    },
    {
      path: '/queues',
      component: QueuesView,
      meta: { title: 'Queues', subtitle: 'Delivery policies, limits, and retry behavior.' }
    },
    {
      path: '/queues/:name',
      component: QueueDetailView,
      meta: { title: 'Queue detail', subtitle: 'Settings, tasks, and failures for one queue.' }
    },
    {
      path: '/tasks',
      component: TasksView,
      meta: { title: 'Tasks', subtitle: 'Inspect, run, replay, and cancel HTTP push tasks.' }
    },
    {
      path: '/failures',
      component: FailuresView,
      meta: { title: 'Failures', subtitle: 'Tasks that gave up, and deliveries that are paused.' }
    },
    {
      path: '/schedules',
      component: SchedulesView,
      meta: { title: 'Schedules', subtitle: 'Recurring cron and @every HTTP push schedules.' }
    },
    {
      path: '/access',
      component: AccessView,
      meta: { title: 'Access', subtitle: 'Issue and revoke scoped API keys for services.' }
    },
    {
      path: '/system',
      component: SystemView,
      meta: { title: 'System', subtitle: 'Prometheus metrics and demo scenarios.' }
    },
    { path: '/:pathMatch(.*)*', redirect: '/overview' }
  ]
})
