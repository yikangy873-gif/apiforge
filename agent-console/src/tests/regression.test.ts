import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import ConnectionDrawer from '@/components/connections/ConnectionDrawer.vue'
import AgentSettingsView from '@/views/AgentSettingsView.vue'
import ClientsView from '@/views/ClientsView.vue'
import TasksView from '@/views/TasksView.vue'
import AppHeader from '@/components/layout/AppHeader.vue'
import ConfirmDialog from '@/components/common/ConfirmDialog.vue'
import { useAuthStore } from '@/stores/auth'
import { ApiError } from '@/types/api'
import * as connApi from '@/api/connections'
import * as agentApi from '@/api/agents'
import * as clientApi from '@/api/clients'
import * as taskApi from '@/api/tasks'
import * as authApi from '@/api/auth'
import type { Connection } from '@/types/connection'
import type { Client } from '@/types/client'

const mockPush = vi.fn()
vi.mock('vue-router', () => ({
  useRouter: () => ({
    push: mockPush
  }),
  useRoute: () => ({
    path: '/models'
  })
}))

describe('Comprehensive Regression Test Suite', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    mockPush.mockReset()
    useAuthStore().clearSession()
  })

  // 1. test后v1→v2→v3→启用保存最新版
  it('1. test后v1→v2→v3→启用保存最新版', async () => {
    const connV1: Connection = {
      id: 'conn-model-1',
      name: '测试模型',
      protocol: 'chat_completions',
      baseUrl: 'https://api.example.com/v1',
      modelId: 'gpt-4o-mini',
      authMode: 'bearer',
      outputMode: 'json_schema',
      timeoutSec: 30,
      maxOutputTokens: 4096,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: true,
      connectionTest: 'untested',
      outputTest: 'untested',
      testedAt: null,
      version: 1
    }

    const connV2: Connection = {
      ...connV1,
      connectionTest: 'passed',
      version: 2
    }

    const connV3: Connection = {
      ...connV2,
      outputTest: 'passed',
      version: 3
    }

    const wrapper = mount(ConnectionDrawer, {
      props: {
        open: true,
        connection: connV1
      }
    })
    await flushPromises()

    // Initially version is 1
    const savePayloads: any[] = []

    // 1) Run Connection Test -> version becomes 2
    vi.spyOn(connApi, 'testConnection').mockResolvedValueOnce({
      passed: true,
      message: '服务连接成功',
      latencyMs: 120
    })
    vi.spyOn(connApi, 'listConnections').mockResolvedValueOnce([connV2])

    const testBtns = wrapper.findAll('.test-row button')
    await testBtns[0].trigger('click') // test connection
    await flushPromises()

    // 2) Run Output Test -> version becomes 3
    vi.spyOn(connApi, 'testConnection').mockResolvedValueOnce({
      passed: true,
      message: '结构化输出验证通过',
      latencyMs: 340
    })
    vi.spyOn(connApi, 'listConnections').mockResolvedValueOnce([connV3])

    const updatedTestBtns = wrapper.findAll('.test-row button')
    await updatedTestBtns[1].trigger('click') // test output
    await flushPromises()

    // Now both tests are passed and version is 3
    expect(wrapper.text()).toContain('双项测试已通过')
    const enableSwitch = wrapper.find('.switch input[type="checkbox"]')
    expect(enableSwitch.attributes('disabled')).toBeUndefined()

    // Toggle enabled
    await enableSwitch.setValue(true)

    // Save configuration
    await wrapper.find('form.drawer-body').trigger('submit.prevent')

    expect(wrapper.emitted('save')).toBeTruthy()
    const lastSave = wrapper.emitted('save')![0][0] as any
    expect(lastSave.version).toBe(3)
    expect(lastSave.enabled).toBe(true)
  })

  // 2. 配置变更不能旧状态启用
  it('2. 配置变更不能旧状态启用', async () => {
    const passedConnection: Connection = {
      id: 'conn-passed-1',
      name: '已通过模型',
      protocol: 'chat_completions',
      baseUrl: 'https://api.example.com/v1',
      modelId: 'gpt-4o',
      authMode: 'bearer',
      outputMode: 'json_schema',
      timeoutSec: 45,
      maxOutputTokens: 8192,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: true,
      connectionTest: 'passed',
      outputTest: 'passed',
      testedAt: '2026-10-15T00:00:00Z',
      version: 5
    }

    const wrapper = mount(ConnectionDrawer, {
      props: {
        open: true,
        connection: passedConnection
      }
    })
    await flushPromises()

    // Initially canEnable is true
    expect(wrapper.find('.switch input[type="checkbox"]').attributes('disabled')).toBeUndefined()

    // Modify a test-affecting configuration field (e.g. baseUrl)
    const baseUrlInput = wrapper.find('input#conn-base-url')
    await baseUrlInput.setValue('https://api.example.com/v2-changed')

    // Now config is dirty: canEnable MUST become false and switch disabled!
    expect(wrapper.find('.switch input[type="checkbox"]').attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('配置已变更，保存后服务端将重置测试状态')

    // Submitting must enforce enabled: false
    await wrapper.find('form.drawer-body').trigger('submit.prevent')
    const saved = wrapper.emitted('save')![0][0] as any
    expect(saved.enabled).toBe(false)
  })

  // 3. test迟到不污染其他连接
  it('3. test迟到不污染其他连接', async () => {
    const connA: Connection = {
      id: 'conn-a',
      name: '模型A',
      protocol: 'chat_completions',
      baseUrl: 'https://a.com',
      modelId: 'model-a',
      authMode: 'bearer',
      outputMode: 'json_schema',
      timeoutSec: 30,
      maxOutputTokens: 2048,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: true,
      connectionTest: 'untested',
      outputTest: 'untested',
      testedAt: null,
      version: 1
    }

    const connB: Connection = {
      id: 'conn-b',
      name: '模型B',
      protocol: 'chat_completions',
      baseUrl: 'https://b.com',
      modelId: 'model-b',
      authMode: 'bearer',
      outputMode: 'json_schema',
      timeoutSec: 30,
      maxOutputTokens: 2048,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: true,
      connectionTest: 'untested',
      outputTest: 'untested',
      testedAt: null,
      version: 1
    }

    // Deferred promise to simulate a slow network test on Conn A
    let resolveTestA: (value: any) => void = () => {}
    const testPromiseA = new Promise((resolve) => {
      resolveTestA = resolve
    })

    vi.spyOn(connApi, 'testConnection').mockImplementation(async (id) => {
      if (id === 'conn-a') return testPromiseA as any
      return { passed: false, message: '', latencyMs: 0 }
    })
    vi.spyOn(connApi, 'listConnections').mockResolvedValue([
      { ...connA, connectionTest: 'passed', version: 2 },
      connB
    ])

    const wrapper = mount(ConnectionDrawer, {
      props: {
        open: true,
        connection: connA
      }
    })
    await flushPromises()

    // Start test on connA
    await wrapper.findAll('.test-row button')[0].trigger('click')

    // While test is pending, user switches to connB
    await wrapper.setProps({ connection: connB })
    await flushPromises()

    // Ensure form is displaying connB
    expect((wrapper.find('input#conn-name').element as HTMLInputElement).value).toBe('模型B')

    // Now connA's test resolves late
    resolveTestA({ passed: true, message: 'Conn A finished', latencyMs: 200 })
    await flushPromises()

    // Conn B's state MUST NOT be updated to 'passed' by Conn A's response!
    expect(wrapper.text()).not.toContain('Conn A finished')
    expect(wrapper.findAll('.test-row')[0].text()).toContain('待测试')
  })

  // 4. 连续Setting保存版本更新与新建version=0
  it('4. 连续Setting保存版本更新与新建version=0', async () => {
    const clients: Client[] = [
      {
        id: 'c1',
        name: 'Client 1',
        tenantIds: ['t1'],
        modelProfileIds: ['m1'],
        enabled: true,
        maxConcurrent: 1,
        agentIds: ['sql-interface'],
        version: 1,
        createdAt: '2026-10-15T00:00:00Z'
      }
    ]

    const connections: Connection[] = [
      {
        id: 'm1',
        name: 'Model 1',
        protocol: 'chat_completions',
        baseUrl: 'https://m.com',
        modelId: 'm1',
        authMode: 'bearer',
        outputMode: 'json_schema',
        timeoutSec: 30,
        maxOutputTokens: 2048,
        reasoningEffort: '',
        enabled: true,
        credentialConfigured: true,
        connectionTest: 'passed',
        outputTest: 'passed',
        testedAt: '2026-10-15T00:00:00Z',
        version: 1
      }
    ]

    vi.spyOn(agentApi, 'listAgents').mockResolvedValue([
      { id: 'sql-interface', name: 'SQL 接口 Agent', available: true, contractVersion: 'sql.generate.v1' }
    ])
    vi.spyOn(agentApi, 'getSqlAgentSettings').mockResolvedValue([])
    vi.spyOn(clientApi, 'listClients').mockResolvedValue(clients)
    vi.spyOn(connApi, 'listConnections').mockResolvedValue(connections)

    let savedVersion = 0
    const saveSpy = vi.spyOn(agentApi, 'saveSqlAgentSetting').mockImplementation(async (payload) => {
      savedVersion++
      return {
        clientId: payload.clientId,
        tenantId: payload.tenantId,
        modelProfileId: payload.modelProfileId,
        enabled: payload.enabled,
        version: savedVersion
      }
    })

    const wrapper = mount(AgentSettingsView)
    await flushPromises()

    await wrapper.find('select#setting-client').setValue('c1')
    await flushPromises()
    await wrapper.find('select#setting-tenant').setValue('t1')
    await flushPromises()
    await wrapper.find('select#setting-model').setValue('m1')
    await flushPromises()

    // 1st Save: brand new setting -> sends version 0
    await wrapper.find('form.setting-form').trigger('submit.prevent')
    await flushPromises()

    expect(saveSpy).toHaveBeenNthCalledWith(1, {
      clientId: 'c1',
      tenantId: 't1',
      modelProfileId: 'm1',
      enabled: true,
      version: 0
    })

    // 2nd Save: consecutive save -> MUST send version 1!
    await wrapper.find('form.setting-form').trigger('submit.prevent')
    await flushPromises()

    expect(saveSpy).toHaveBeenNthCalledWith(2, {
      clientId: 'c1',
      tenantId: 't1',
      modelProfileId: 'm1',
      enabled: true,
      version: 1
    })
  })

  // 5. client切换清tenant
  it('5. client切换清tenant', async () => {
    const clients: Client[] = [
      {
        id: 'c1',
        name: 'Client 1',
        tenantIds: ['t1-alpha'],
        modelProfileIds: ['m1'],
        enabled: true,
        maxConcurrent: 1,
        agentIds: ['sql-interface'],
        version: 1,
        createdAt: '2026-10-15T00:00:00Z'
      },
      {
        id: 'c2',
        name: 'Client 2',
        tenantIds: ['t2-beta'],
        modelProfileIds: ['m1'],
        enabled: true,
        maxConcurrent: 1,
        agentIds: ['sql-interface'],
        version: 1,
        createdAt: '2026-10-15T00:00:00Z'
      }
    ]

    vi.spyOn(agentApi, 'listAgents').mockResolvedValue([])
    vi.spyOn(agentApi, 'getSqlAgentSettings').mockResolvedValue([])
    vi.spyOn(clientApi, 'listClients').mockResolvedValue(clients)
    vi.spyOn(connApi, 'listConnections').mockResolvedValue([])

    const wrapper = mount(AgentSettingsView)
    await flushPromises()

    // Select c1 and its tenant t1-alpha
    await wrapper.find('select#setting-client').setValue('c1')
    await flushPromises()
    await wrapper.find('select#setting-tenant').setValue('t1-alpha')
    await flushPromises()

    expect((wrapper.find('select#setting-tenant').element as HTMLSelectElement).value).toBe('t1-alpha')

    // Switch to c2
    await wrapper.find('select#setting-client').setValue('c2')
    await flushPromises()

    // Tenant MUST be reset and not retain t1-alpha
    expect((wrapper.find('select#setting-tenant').element as HTMLSelectElement).value).toBe('')
  })

  // 6. 重复提交仅一次 (防双击)
  it('6. 重复提交仅一次 (防双击)', async () => {
    vi.spyOn(clientApi, 'listClients').mockResolvedValue([])
    vi.spyOn(connApi, 'listConnections').mockResolvedValue([])

    let resolveCreate: (value: any) => void = () => {}
    const deferredCreate = new Promise((resolve) => {
      resolveCreate = resolve
    })

    const createSpy = vi.spyOn(clientApi, 'createClient').mockReturnValue(deferredCreate as any)

    const wrapper = mount(ClientsView)
    await flushPromises()

    // Open modal
    await wrapper.find('.header-action-row button').trigger('click')
    await wrapper.find('input#client-name').setValue('系统A')
    await wrapper.find('input#client-tenants').setValue('tenant-1')

    // Double click submit form rapidly
    const form = wrapper.find('form.modal-body')
    await form.trigger('submit.prevent')
    await form.trigger('submit.prevent')

    // Only one network call should have been made
    expect(createSpy).toHaveBeenCalledTimes(1)

    // Resolve create
    resolveCreate({
      client: { id: 'c-new', name: '系统A', tenantIds: ['tenant-1'], modelProfileIds: [], enabled: true, maxConcurrent: 1, agentIds: ['sql-interface'], version: 1, createdAt: '' },
      credential: 'token-123'
    })
    await flushPromises()
  })

  // 7. 当前表单/确认框失败可见
  it('7. 当前表单/确认框失败可见', async () => {
    // A. ConnectionDrawer displays saveError inside drawer
    const drawerWrapper = mount(ConnectionDrawer, {
      props: {
        open: true,
        connection: null,
        saveError: new ApiError(409, {
          code: 'CONNECTION_CONFLICT',
          message: '数据已被修改，请刷新后重试',
          requestId: 'req-409'
        })
      }
    })
    await flushPromises()

    expect(drawerWrapper.find('.error-alert').exists()).toBe(true)
    expect(drawerWrapper.text()).toContain('数据已被修改，请刷新后重试')
    expect(drawerWrapper.text()).toContain('CONNECTION_CONFLICT')

    // B. ConfirmDialog displays error inside dialog
    const dialogWrapper = mount(ConfirmDialog, {
      props: {
        open: true,
        title: '确认删除',
        message: '确定删除？',
        error: new ApiError(409, {
          code: 'DELETE_CONFLICT',
          message: '资源正被使用，无法删除',
          requestId: 'req-del-409'
        })
      }
    })
    await flushPromises()

    expect(dialogWrapper.find('.error-alert').exists()).toBe(true)
    expect(dialogWrapper.text()).toContain('资源正被使用，无法删除')
    expect(dialogWrapper.text()).toContain('DELETE_CONFLICT')
  })

  // 8. logout失败可重试，401清会话
  it('8. logout失败可重试，401清会话', async () => {
    const authStore = useAuthStore()
    authStore.setSession({ username: 'admin', csrfToken: 'token' })

    // 1) 500 error on logout: should NOT clear session or redirect, should display error
    vi.spyOn(authApi, 'logout').mockRejectedValueOnce(new Error('服务端故障'))

    const wrapper = mount(AppHeader)
    await flushPromises()

    const logoutBtn = wrapper.find('.logout-btn')
    await logoutBtn.trigger('click')
    await flushPromises()

    // Session remains active!
    expect(authStore.isAuthenticated.value).toBe(true)
    expect(mockPush).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('服务端故障')

    // Retry logout: this time succeeds
    vi.spyOn(authApi, 'logout').mockResolvedValueOnce(undefined)
    await logoutBtn.trigger('click')
    await flushPromises()

    expect(authStore.isAuthenticated.value).toBe(false)
    expect(mockPush).toHaveBeenCalledWith('/login')

    // 2) 401 on logout: clears session and redirects
    authStore.setSession({ username: 'admin', csrfToken: 'token' })
    mockPush.mockReset()
    vi.spyOn(authApi, 'logout').mockRejectedValueOnce(new ApiError(401, { code: 'UNAUTHORIZED', message: '', requestId: '' }))

    await logoutBtn.trigger('click')
    await flushPromises()

    expect(authStore.isAuthenticated.value).toBe(false)
    expect(mockPush).toHaveBeenCalledWith('/login')
  })

  // 9. 焦点与ESC行为
  it('9. 焦点与ESC行为', async () => {
    let cancelFired = false
    const wrapper = mount(ConfirmDialog, {
      props: {
        open: true,
        title: '测试弹窗',
        message: '内容',
        loading: false
      },
      attrs: {
        onCancel: () => { cancelFired = true }
      }
    })
    await flushPromises()

    // ESC triggers cancel when not loading
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    expect(cancelFired).toBe(true)

    // When loading is true, ESC should NOT cancel
    cancelFired = false
    await wrapper.setProps({ loading: true })
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    expect(cancelFired).toBe(false)
  })
})
