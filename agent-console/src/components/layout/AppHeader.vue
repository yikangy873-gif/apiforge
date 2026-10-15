<script setup lang="ts">
import { ref, computed } from 'vue'
import { useAuthStore } from '@/stores/auth'
import { logout } from '@/api/auth'
import { useRouter } from 'vue-router'
import { ApiError } from '@/types/api'

defineProps<{
  sidebarOpen?: boolean
}>()

const emit = defineEmits<{
  (e: 'toggleSidebar'): void
}>()

const authStore = useAuthStore()
const router = useRouter()
const currentUsername = computed(() => authStore.username.value || '管理员')

const isLoggingOut = ref(false)
const logoutError = ref<string | null>(null)

async function handleLogout() {
  if (isLoggingOut.value) return
  logoutError.value = null
  isLoggingOut.value = true

  try {
    await logout()
    authStore.clearSession()
    router.push('/login')
  } catch (err: unknown) {
    if (err instanceof ApiError && err.status === 401) {
      // 401 means server session is already invalid
      authStore.clearSession()
      router.push('/login')
      return
    }

    // Do NOT mask network or 5xx errors as success!
    if (err instanceof Error) {
      logoutError.value = err.message || '退出登录失败，请重试'
    } else {
      logoutError.value = '退出登录遇到网络或服务错误，请重试'
    }
  } finally {
    isLoggingOut.value = false
  }
}
</script>

<template>
  <header class="app-header">
    <div class="header-left">
      <button
        type="button"
        class="menu-toggle"
        aria-label="切换侧边栏"
        @click="emit('toggleSidebar')"
      >
        ☰
      </button>

      <div class="brand">
        <div class="brand-logo">
          <svg viewBox="0 0 24 24" width="20" height="20" fill="white">
            <rect width="24" height="24" rx="6" fill="#2563eb" />
            <path d="M7 8h10M7 12h10M7 16h6" stroke="white" stroke-width="2" stroke-linecap="round" />
          </svg>
        </div>
        <span class="brand-title">公共 Agent 服务</span>
      </div>
    </div>

    <div class="header-right">
      <div v-if="logoutError" class="logout-error-banner" role="alert">
        <span>{{ logoutError }}</span>
        <button
          type="button"
          class="clear-err-btn"
          aria-label="关闭提示"
          @click="logoutError = null"
        >
          ✕
        </button>
      </div>

      <span class="console-label">管理控制台</span>
      <div class="divider" />
      <div class="user-profile">
        <div class="avatar-badge">管</div>
        <span class="username" :title="currentUsername">
          {{ currentUsername }}
        </span>
        <button
          type="button"
          class="logout-btn"
          :disabled="isLoggingOut"
          title="退出登录"
          @click="handleLogout"
        >
          {{ isLoggingOut ? '退出中...' : '退出' }}
        </button>
      </div>
    </div>
  </header>
</template>

<style scoped>
.app-header {
  height: 56px;
  background-color: #ffffff;
  border-bottom: 1px solid var(--color-border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 1.25rem;
  z-index: 20;
  position: relative;
  min-width: 0;
}

.header-left {
  display: flex;
  align-items: center;
  gap: 0.75rem;
  min-width: 0;
  flex-shrink: 0;
}

.menu-toggle {
  display: none;
  background: none;
  border: none;
  font-size: 1.25rem;
  color: var(--color-text-main);
  cursor: pointer;
  padding: 0.25rem;
}

@media (max-width: 768px) {
  .menu-toggle {
    display: block;
  }
}

.brand {
  display: flex;
  align-items: center;
  gap: 0.5rem;
}

.brand-logo {
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.brand-title {
  font-size: 1rem;
  font-weight: 600;
  color: var(--color-text-main);
  letter-spacing: -0.01em;
  white-space: nowrap;
}

.header-right {
  display: flex;
  align-items: center;
  gap: 0.75rem;
  min-width: 0;
}

.logout-error-banner {
  background-color: var(--color-danger-bg);
  color: var(--color-danger);
  border: 1px solid #fecaca;
  font-size: 0.75rem;
  padding: 0.2rem 0.5rem;
  border-radius: var(--radius-sm);
  display: flex;
  align-items: center;
  gap: 0.375rem;
  white-space: nowrap;
}

.clear-err-btn {
  background: none;
  border: none;
  color: var(--color-danger);
  font-size: 0.75rem;
  cursor: pointer;
  padding: 0;
}

.console-label {
  font-size: 0.8125rem;
  color: var(--color-text-muted);
  white-space: nowrap;
}

.divider {
  width: 1px;
  height: 16px;
  background-color: var(--color-border);
}

.user-profile {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  min-width: 0;
}

.avatar-badge {
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background-color: #e0e7ff;
  color: #4338ca;
  font-size: 0.75rem;
  font-weight: 600;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.username {
  font-size: 0.8125rem;
  color: var(--color-text-main);
  font-weight: 500;
  max-width: 100px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.logout-btn {
  background: none;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-sm);
  padding: 0.2rem 0.45rem;
  font-size: 0.75rem;
  color: var(--color-text-sub);
  white-space: nowrap;
  flex-shrink: 0;
}

.logout-btn:hover:not(:disabled) {
  background-color: #f8fafc;
  color: var(--color-danger);
  border-color: #fca5a5;
}

.logout-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

@media (max-width: 480px) {
  .app-header {
    padding: 0 0.625rem;
  }
  .console-label, .divider {
    display: none;
  }
  .username {
    max-width: 60px;
  }
  .brand-title {
    font-size: 0.875rem;
  }
}
</style>
