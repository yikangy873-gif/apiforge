import { createRouter, createWebHistory } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { getSession } from '@/api/auth'
import { onUnauthorized } from '@/api/client'

import LoginView from '@/views/LoginView.vue'
import ModelServicesView from '@/views/ModelServicesView.vue'
import AgentSettingsView from '@/views/AgentSettingsView.vue'
import ClientsView from '@/views/ClientsView.vue'
import TasksView from '@/views/TasksView.vue'

const routes = [
  {
    path: '/login',
    name: 'login',
    component: LoginView,
    meta: { public: true }
  },
  {
    path: '/models',
    name: 'models',
    component: ModelServicesView
  },
  {
    path: '/agents',
    name: 'agents',
    component: AgentSettingsView
  },
  {
    path: '/clients',
    name: 'clients',
    component: ClientsView
  },
  {
    path: '/tasks',
    name: 'tasks',
    component: TasksView
  },
  {
    path: '/',
    redirect: '/models'
  },
  {
    path: '/:pathMatch(.*)*',
    redirect: '/models'
  }
]

export const router = createRouter({
  history: createWebHistory(),
  routes
})

// Listen to 401 events from API client
onUnauthorized(() => {
  if (router.currentRoute.value.path !== '/login') {
    router.push('/login')
  }
})

// Global auth guard
router.beforeEach(async (to) => {
  const authStore = useAuthStore()

  // Attempt to recover session via GET /admin/v1/session on initial load
  if (!authStore.hasCheckedSession.value) {
    try {
      const session = await getSession()
      authStore.setSession(session)
    } catch {
      authStore.clearSession()
    }
  }

  const isPublic = to.meta.public === true

  if (!isPublic && !authStore.isAuthenticated.value) {
    return { path: '/login', query: to.fullPath !== '/' ? { redirect: to.fullPath } : undefined }
  }

  if (isPublic && authStore.isAuthenticated.value && to.path === '/login') {
    return { path: '/models' }
  }
})
