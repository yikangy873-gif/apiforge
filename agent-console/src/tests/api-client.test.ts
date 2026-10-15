import { describe, it, expect, beforeEach, vi } from 'vitest'
import { request, onUnauthorized } from '@/api/client'
import { useAuthStore } from '@/stores/auth'
import { ApiError } from '@/types/api'

describe('API Client & CSRF & Error Handling', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    useAuthStore().clearSession()
  })

  it('injects X-CSRF-Token on POST, PUT, DELETE requests when token exists in memory', async () => {
    const authStore = useAuthStore()
    authStore.setSession({
      username: 'admin',
      csrfToken: 'test-csrf-token-12345'
    })

    const fetchMock = vi.fn().mockResolvedValue({
      status: 200,
      ok: true,
      headers: new Headers({ 'content-type': 'application/json' }),
      json: async () => ({ success: true })
    })
    vi.stubGlobal('fetch', fetchMock)

    // Test POST
    await request('/admin/v1/test', {
      method: 'POST',
      body: JSON.stringify({ a: 1 })
    })

    expect(fetchMock).toHaveBeenCalledTimes(1)
    const callArgs = fetchMock.mock.calls[0]
    expect(callArgs[1].headers['X-CSRF-Token']).toBe('test-csrf-token-12345')
    expect(callArgs[1].credentials).toBe('same-origin')

    // Test PUT
    await request('/admin/v1/test', {
      method: 'PUT',
      body: JSON.stringify({ a: 2 })
    })
    expect(fetchMock.mock.calls[1][1].headers['X-CSRF-Token']).toBe('test-csrf-token-12345')

    // Test DELETE
    await request('/admin/v1/test', {
      method: 'DELETE'
    })
    expect(fetchMock.mock.calls[2][1].headers['X-CSRF-Token']).toBe('test-csrf-token-12345')

    // GET should NOT send X-CSRF-Token
    await request('/admin/v1/test', {
      method: 'GET'
    })
    expect(fetchMock.mock.calls[3][1].headers['X-CSRF-Token']).toBeUndefined()
  })

  it('handles 401: clears in-memory session, triggers unauthorized listeners, and throws ApiError', async () => {
    const authStore = useAuthStore()
    authStore.setSession({
      username: 'admin',
      csrfToken: 'valid-token'
    })

    const unauthorizedSpy = vi.fn()
    const unsubscribe = onUnauthorized(unauthorizedSpy)

    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        status: 401,
        ok: false,
        headers: new Headers({ 'content-type': 'application/json' }),
        json: async () => ({
          code: 'UNAUTHORIZED',
          message: '登录已过期',
          requestId: 'req-401'
        })
      })
    )

    await expect(request('/admin/v1/protected')).rejects.toThrow(ApiError)
    expect(authStore.isAuthenticated.value).toBe(false)
    expect(authStore.getCsrfToken()).toBeNull()
    expect(unauthorizedSpy).toHaveBeenCalledTimes(1)

    unsubscribe()
  })

  it('handles 204 No Content without crashing', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        status: 204,
        ok: true,
        headers: new Headers()
      })
    )

    const result = await request<void>('/admin/v1/session', {
      method: 'DELETE'
    })

    expect(result).toBeUndefined()
  })

  it('parses structured API errors with code, message, and requestId', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        status: 409,
        ok: false,
        headers: new Headers({ 'content-type': 'application/json' }),
        json: async () => ({
          code: 'CONNECTION_IN_USE',
          message: '模型连接正被接入系统使用，无法删除',
          requestId: 'req-err-409'
        })
      })
    )

    try {
      await request('/admin/v1/model-connections/conn-1', {
        method: 'DELETE'
      })
      expect.unreachable('Should have thrown an ApiError')
    } catch (err) {
      expect(err).toBeInstanceOf(ApiError)
      const apiErr = err as ApiError
      expect(apiErr.status).toBe(409)
      expect(apiErr.code).toBe('CONNECTION_IN_USE')
      expect(apiErr.message).toBe('模型连接正被接入系统使用，无法删除')
      expect(apiErr.requestId).toBe('req-err-409')
    }
  })
})
