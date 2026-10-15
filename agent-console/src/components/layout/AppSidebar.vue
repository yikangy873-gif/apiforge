<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { getLiveHealth } from '@/api/tasks'

defineProps<{
  open?: boolean
}>()

const emit = defineEmits<{
  (e: 'close'): void
}>()

const route = useRoute()
const healthStatus = ref<'UP' | 'DOWN' | 'CHECKING'>('CHECKING')

async function checkHealth() {
  try {
    const res = await getLiveHealth()
    healthStatus.value = res.status === 'UP' ? 'UP' : 'DOWN'
  } catch {
    healthStatus.value = 'DOWN'
  }
}

onMounted(() => {
  checkHealth()
})

const menuItems = [
  {
    path: '/models',
    name: '模型服务',
    icon: 'M4 6h16M4 12h16M4 18h16'
  },
  {
    path: '/agents',
    name: 'Agent 配置',
    icon: 'M12 2v2m0 16v2m-8-10H2m20 0h-2m-2.93-7.07l-1.41 1.41M6.34 17.66l-1.41 1.41m0-14.14l1.41 1.41m11.32 11.32l1.41 1.41'
  },
  {
    path: '/clients',
    name: '接入系统',
    icon: 'M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71'
  },
  {
    path: '/tasks',
    name: '任务记录',
    icon: 'M9 5H7a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V7a2 2 0 0 0-2-2h-2M9 5a2 2 0 0 1 2-2h2a2 2 0 0 1 2 2m-6 9l2 2 4-4'
  }
]
</script>

<template>
  <aside :class="['app-sidebar', { 'is-open': open }]">
    <nav class="sidebar-nav">
      <ul class="nav-list">
        <li v-for="item in menuItems" :key="item.path">
          <RouterLink
            :to="item.path"
            class="nav-link"
            :class="{ active: route.path.startsWith(item.path) }"
            @click="emit('close')"
          >
            <svg
              class="nav-icon"
              viewBox="0 0 24 24"
              width="18"
              height="18"
              fill="none"
              stroke="currentColor"
              stroke-width="2"
              stroke-linecap="round"
              stroke-linejoin="round"
            >
              <path :d="item.icon" />
            </svg>
            <span class="nav-text">{{ item.name }}</span>
          </RouterLink>
        </li>
      </ul>
    </nav>

    <div class="sidebar-footer">
      <div class="deploy-mode">
        <svg
          class="deploy-icon"
          viewBox="0 0 24 24"
          width="16"
          height="16"
          fill="none"
          stroke="currentColor"
          stroke-width="2"
        >
          <rect x="2" y="2" width="20" height="8" rx="2" />
          <rect x="2" y="14" width="20" height="8" rx="2" />
          <line x1="6" y1="6" x2="6.01" y2="6" />
          <line x1="6" y1="18" x2="6.01" y2="18" />
        </svg>
        <span class="deploy-text">独立部署</span>
        <span
          class="health-dot"
          :class="healthStatus === 'UP' ? 'healthy' : 'unhealthy'"
          :title="healthStatus === 'UP' ? '服务状态：正常' : '服务状态：未就绪'"
        />
      </div>
    </div>
  </aside>
</template>

<style scoped>
.app-sidebar {
  width: 200px;
  background-color: var(--color-sidebar);
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  border-right: 1px solid #1e293b;
  flex-shrink: 0;
  transition: transform 0.2s ease;
}

@media (max-width: 768px) {
  .app-sidebar {
    position: fixed;
    top: 56px;
    bottom: 0;
    left: 0;
    z-index: 100;
    transform: translateX(-100%);
  }
  .app-sidebar.is-open {
    transform: translateX(0);
    box-shadow: var(--shadow-lg);
  }
}

.sidebar-nav {
  padding: 1rem 0.5rem;
}

.nav-list {
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 0.25rem;
}

.nav-link {
  display: flex;
  align-items: center;
  gap: 0.75rem;
  padding: 0.625rem 0.875rem;
  border-radius: var(--radius-md);
  color: #94a3b8;
  text-decoration: none;
  font-size: 0.875rem;
  font-weight: 500;
  transition: all 0.15s;
}

.nav-link:hover {
  background-color: var(--color-sidebar-hover);
  color: #ffffff;
}

.nav-link.active {
  background-color: var(--color-sidebar-active);
  color: #ffffff;
}

.nav-icon {
  flex-shrink: 0;
}

.sidebar-footer {
  padding: 1rem;
  border-top: 1px solid #1e293b;
}

.deploy-mode {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  color: #64748b;
  font-size: 0.75rem;
}

.deploy-icon {
  flex-shrink: 0;
}

.health-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  margin-left: auto;
}

.health-dot.healthy {
  background-color: #22c55e;
  box-shadow: 0 0 6px #22c55e;
}

.health-dot.unhealthy {
  background-color: #f59e0b;
}
</style>
