import { ref, computed } from 'vue'
import type { SessionResponse } from '@/types/auth'

// IN-MEMORY ONLY state. Never write to localStorage or sessionStorage!
const _username = ref<string | null>(null)
const _csrfToken = ref<string | null>(null)
const _isAuthenticated = ref<boolean>(false)
const _hasCheckedSession = ref<boolean>(false)

export function useAuthStore() {
  const username = computed(() => _username.value)
  const csrfToken = computed(() => _csrfToken.value)
  const isAuthenticated = computed(() => _isAuthenticated.value)
  const hasCheckedSession = computed(() => _hasCheckedSession.value)

  function setSession(session: SessionResponse) {
    _username.value = session.username
    _csrfToken.value = session.csrfToken
    _isAuthenticated.value = true
    _hasCheckedSession.value = true
  }

  function clearSession() {
    _username.value = null
    _csrfToken.value = null
    _isAuthenticated.value = false
    _hasCheckedSession.value = true
  }

  function getCsrfToken(): string | null {
    return _csrfToken.value
  }

  return {
    username,
    csrfToken,
    isAuthenticated,
    hasCheckedSession,
    setSession,
    clearSession,
    getCsrfToken
  }
}
