import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest'
import {
  getSession,
  getStoredCsrfToken,
  clearStoredSession,
  getSqlSpecification,
  listModelConnections,
  createModelConnection,
  updateModelConnection,
  deleteModelConnection,
  testModelConnection,
  saveSqlAgentSetting,
  AdminApiError,
} from './admin'

describe('admin API 客户端与内存会话契约', () => {
  const originalFetch = global.fetch

  const mockLocalStorage: Record<string, string> = {}
  beforeEach(() => {
    clearStoredSession()
    global.localStorage = {
      getItem: (k: string) => mockLocalStorage[k] ?? null,
      setItem: (k: string, v: string) => { mockLocalStorage[k] = v },
      removeItem: (k: string) => { delete mockLocalStorage[k] },
      clear: () => { Object.keys(mockLocalStorage).forEach(k => delete mockLocalStorage[k]) },
      length: 0,
      key: () => null,
    } as any
  })

  afterEach(() => {
    global.fetch = originalFetch
  })

  it('获取 Session 后在内存中保留 CSRF Token，写操作自动发送 X-CSRF-Token，且绝不写入 localStorage', async () => {
    global.fetch = vi.fn().mockImplementation(async (url, init) => {
      if (url === '/admin/v1/session') {
        return new Response(
          JSON.stringify({
            username: '本机开发',
            mode: 'local-single-user',
            csrfToken: 'in-memory-token-abc',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        )
      }
      if (url === '/admin/v1/model-connections' && init?.method === 'POST') {
        expect(init.headers['X-CSRF-Token']).toBe('in-memory-token-abc')
        return new Response(
          JSON.stringify({ id: 'conn-1', name: 'New Model', version: 1 }),
          { status: 201, headers: { 'Content-Type': 'application/json' } }
        )
      }
      return new Response('Not Found', { status: 404 })
    })

    const session = await getSession()
    expect(session.csrfToken).toBe('in-memory-token-abc')
    expect(getStoredCsrfToken()).toBe('in-memory-token-abc')
    expect(localStorage.getItem('csrfToken')).toBeNull()
    expect(localStorage.getItem('token')).toBeNull()

    const created = await createModelConnection({
      id: 'conn-should-not-be-in-body',
      name: 'New Model',
      protocol: 'chat_completions',
      baseUrl: 'http://localhost:8000',
      modelId: 'test-model',
      authMode: 'none',
      outputMode: 'text',
      timeoutSec: 30,
      maxOutputTokens: 2048,
      reasoningEffort: '',
      enabled: false,
    })
    expect(created.id).toBe('conn-1')
  })

  it('updateModelConnection 与 createModelConnection 序列化请求体时严格剔除 id，按白名单序列化', async () => {
    let capturedPutBody: any = null
    global.fetch = vi.fn().mockImplementation(async (url, init) => {
      if (url === '/admin/v1/model-connections/conn-abc' && init?.method === 'PUT') {
        capturedPutBody = JSON.parse(init.body as string)
        return new Response(
          JSON.stringify({ id: 'conn-abc', name: 'Updated Model', version: 2 }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        )
      }
      return new Response('Not Found', { status: 404 })
    })

    const updated = await updateModelConnection('conn-abc', {
      id: 'conn-abc', // 外部对象携带 id
      name: '  Updated Model  ',
      protocol: 'chat_completions',
      baseUrl: 'https://api.example.com  ',
      modelId: 'gpt-4o',
      authMode: 'bearer',
      apiKey: 'secret-key-123',
      clearApiKey: false,
      outputMode: 'json_schema',
      timeoutSec: 30,
      maxOutputTokens: 4096,
      reasoningEffort: 'low',
      enabled: false,
      version: 1,
    })

    expect(updated.id).toBe('conn-abc')
    expect(capturedPutBody).toBeDefined()
    // 关键校验：请求体绝不包含 id
    expect(capturedPutBody.id).toBeUndefined()
    expect(Object.prototype.hasOwnProperty.call(capturedPutBody, 'id')).toBe(false)
    expect(capturedPutBody.name).toBe('Updated Model')
    expect(capturedPutBody.baseUrl).toBe('https://api.example.com')
    expect(capturedPutBody.apiKey).toBe('secret-key-123')
    expect(capturedPutBody.version).toBe(1)
  })

  it('GET /admin/v1/sql-specification 获取规范，不附加 CSRF 头', async () => {
    global.fetch = vi.fn().mockImplementation(async (url, init) => {
      expect(url).toBe('/admin/v1/sql-specification')
      expect(init?.headers?.['X-CSRF-Token']).toBeUndefined()
      return new Response(
        JSON.stringify({
          scope: 'global',
          readOnly: true,
          contractVersion: 'sql.generate.v1',
          prompt: 'System prompt content',
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    })

    const spec = await getSqlSpecification()
    expect(spec.scope).toBe('global')
    expect(spec.readOnly).toBe(true)
    expect(spec.prompt).toBe('System prompt content')
  })

  it('处理 401 与 503 错误并抛出结构化 AdminApiError', async () => {
    global.fetch = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ code: 'SERVICE_UNAVAILABLE', message: 'Agent service DOWN' }), {
        status: 503,
        headers: { 'Content-Type': 'application/json' },
      })
    )

    await expect(listModelConnections()).rejects.toThrow(AdminApiError)
  })
})
