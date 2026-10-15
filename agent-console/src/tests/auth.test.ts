import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import LoginView from '@/views/LoginView.vue'
import { useAuthStore } from '@/stores/auth'
import * as authApi from '@/api/auth'

const mockPush = vi.fn()
vi.mock('vue-router', () => ({
  useRouter: () => ({
    push: mockPush
  })
}))

describe('Auth & LoginView behavior', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    useAuthStore().clearSession()
    mockPush.mockReset()
    localStorage.clear()
    sessionStorage.clear()
  })

  it('clears password from memory/input immediately upon submission', async () => {
    const loginSpy = vi.spyOn(authApi, 'login').mockResolvedValue({
      username: 'admin',
      csrfToken: 'csrf-123'
    })

    const wrapper = mount(LoginView)
    const usernameInput = wrapper.find('input#login-username')
    const passwordInput = wrapper.find('input#login-password')

    await usernameInput.setValue('admin')
    await passwordInput.setValue('SuperSecretPassword123!')

    expect((passwordInput.element as HTMLInputElement).value).toBe('SuperSecretPassword123!')

    await wrapper.find('form').trigger('submit.prevent')

    // Password must be instantly cleared from input and component state
    expect((passwordInput.element as HTMLInputElement).value).toBe('')
    expect(loginSpy).toHaveBeenCalledWith({
      username: 'admin',
      password: 'SuperSecretPassword123!'
    })

    // Session saved in memory
    const authStore = useAuthStore()
    expect(authStore.isAuthenticated.value).toBe(true)
    expect(authStore.username.value).toBe('admin')
    expect(authStore.getCsrfToken()).toBe('csrf-123')

    // Redirected to /models
    expect(mockPush).toHaveBeenCalledWith('/models')

    // Absolutely NO secrets in localStorage or sessionStorage
    expect(localStorage.length).toBe(0)
    expect(sessionStorage.length).toBe(0)
  })

  it('shows legible error alert when login fails', async () => {
    vi.spyOn(authApi, 'login').mockRejectedValue({
      status: 401,
      code: 'INVALID_CREDENTIALS',
      message: '用户名或密码错误',
      requestId: 'req-login-fail'
    })

    const wrapper = mount(LoginView)
    await wrapper.find('input#login-username').setValue('wronguser')
    await wrapper.find('input#login-password').setValue('wrongpass')
    await wrapper.find('form').trigger('submit.prevent')

    await wrapper.vm.$nextTick()
    await wrapper.vm.$nextTick()

    expect(wrapper.text()).toContain('用户名或密码错误')
    expect(wrapper.text()).toContain('INVALID_CREDENTIALS')
    expect(useAuthStore().isAuthenticated.value).toBe(false)
  })
})
