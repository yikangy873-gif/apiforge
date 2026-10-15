<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { login } from '@/api/auth'
import { useAuthStore } from '@/stores/auth'
import ErrorAlert from '@/components/common/ErrorAlert.vue'

const router = useRouter()
const authStore = useAuthStore()

const username = ref('')
const password = ref('')
const loading = ref(false)
const loginError = ref<unknown>(null)

async function handleLogin() {
  loginError.value = null
  const user = username.value.trim()
  const pass = password.value

  // Instantly clear password from memory/form
  password.value = ''

  if (!user || !pass) {
    loginError.value = new Error('请输入用户名与密码')
    return
  }

  loading.value = true
  try {
    const res = await login({
      username: user,
      password: pass
    })
    authStore.setSession(res)
    router.push('/models')
  } catch (err) {
    loginError.value = err
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <div class="login-card">
      <div class="login-header">
        <div class="logo-circle">
          <svg viewBox="0 0 24 24" width="28" height="28" fill="white">
            <rect width="24" height="24" rx="6" fill="#2563eb" />
            <path d="M7 8h10M7 12h10M7 16h6" stroke="white" stroke-width="2" stroke-linecap="round" />
          </svg>
        </div>
        <h1 class="login-title">公共 Agent 服务</h1>
        <p class="login-subtitle">管理控制台登录</p>
      </div>

      <ErrorAlert
        v-if="loginError"
        :error="loginError"
        @dismiss="loginError = null"
      />

      <form class="login-form" @submit.prevent="handleLogin">
        <div class="form-group">
          <label class="form-label required" for="login-username">用户名</label>
          <input
            id="login-username"
            v-model="username"
            type="text"
            class="form-input"
            placeholder="请输入管理员用户名"
            autocomplete="username"
            required
            :disabled="loading"
          />
        </div>

        <div class="form-group">
          <label class="form-label required" for="login-password">密码</label>
          <input
            id="login-password"
            v-model="password"
            type="password"
            class="form-input"
            placeholder="请输入管理员密码"
            autocomplete="current-password"
            required
            :disabled="loading"
          />
        </div>

        <div class="security-tip">
          <span>🔒 会话与令牌仅在内存中保存，未写入本地存储，关闭浏览器或退出登录后失效。</span>
        </div>

        <button
          type="submit"
          class="btn btn-primary login-btn"
          :disabled="loading"
        >
          {{ loading ? '登录中...' : '登 录' }}
        </button>
      </form>
    </div>
  </div>
</template>

<style scoped>
.login-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background-color: var(--color-bg-app);
  padding: 1.5rem;
}

.login-card {
  width: 100%;
  max-width: 400px;
  background-color: #ffffff;
  border-radius: var(--radius-xl);
  box-shadow: var(--shadow-lg);
  border: 1px solid var(--color-border);
  padding: 2.25rem 2rem;
}

.login-header {
  text-align: center;
  margin-bottom: 1.75rem;
}

.logo-circle {
  display: flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 0.75rem;
}

.login-title {
  font-size: 1.25rem;
  font-weight: 700;
  color: var(--color-text-main);
  letter-spacing: -0.01em;
}

.login-subtitle {
  font-size: 0.8125rem;
  color: var(--color-text-muted);
  margin-top: 0.25rem;
}

.security-tip {
  font-size: 0.75rem;
  color: var(--color-text-muted);
  background-color: #f8fafc;
  border-radius: var(--radius-sm);
  padding: 0.5rem 0.75rem;
  margin-bottom: 1.25rem;
  line-height: 1.4;
}

.login-btn {
  width: 100%;
  padding: 0.625rem;
  font-size: 0.9375rem;
  font-weight: 600;
}
</style>
