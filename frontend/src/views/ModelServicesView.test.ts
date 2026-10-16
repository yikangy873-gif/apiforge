import { describe, expect, it, vi, beforeEach } from 'vitest'
import { createSSRApp, defineComponent, h, createRenderer, nextTick } from 'vue'
import * as Vue from 'vue'
import { renderToString } from '@vue/server-renderer'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from '@vue/compiler-sfc'
import { transformSync } from 'esbuild'

const mockGetSession = vi.fn()
const mockListModelConnections = vi.fn()
const mockListAdminClients = vi.fn()
const mockListAgents = vi.fn()
const mockGetSqlAgentSettings = vi.fn()

const mockCreateModelConnection = vi.fn()
const mockUpdateModelConnection = vi.fn()

vi.mock('../api/admin', () => ({
  getSession: () => mockGetSession(),
  listModelConnections: () => mockListModelConnections(),
  listAdminClients: () => mockListAdminClients(),
  listAgents: () => mockListAgents(),
  getSqlAgentSettings: () => mockGetSqlAgentSettings(),
  createModelConnection: (...args: any[]) => mockCreateModelConnection(...args),
  updateModelConnection: (...args: any[]) => mockUpdateModelConnection(...args),
  deleteModelConnection: vi.fn(),
  testModelConnection: vi.fn(),
  saveSqlAgentSetting: vi.fn(),
}))

vi.mock('vue-router', () => ({
  useRoute: () => ({ path: '/model-services' }),
  useRouter: () => ({ push: vi.fn() }),
}))

import ModelServicesView from './ModelServicesView.vue'

describe('ModelServicesView 模型管理集成视图', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('正确渲染模型管理列表、新增按钮与 SQL Agent 默认模型绑定区域', async () => {
    mockGetSession.mockResolvedValue({
      username: '本机开发',
      mode: 'local-single-user',
      csrfToken: 'test-csrf-token',
    })
    mockListModelConnections.mockResolvedValue([
      {
        id: 'conn-deepseek',
        name: 'DeepSeek Chat',
        protocol: 'chat_completions',
        baseUrl: 'https://api.deepseek.com',
        modelId: 'deepseek-chat',
        authMode: 'bearer',
        outputMode: 'json_object',
        timeoutSec: 30,
        maxOutputTokens: 4096,
        reasoningEffort: '',
        enabled: true,
        credentialConfigured: true,
        connectionTest: 'passed',
        outputTest: 'passed',
        testedAt: '2026-10-15T10:00:00Z',
        version: 1,
      },
    ])
    mockListAdminClients.mockResolvedValue([
      {
        id: 'client-lingye',
        name: '灵页接口工厂',
        tenantIds: ['tenant-default'],
        modelProfileIds: ['conn-deepseek'],
        enabled: true,
        maxConcurrent: 1,
        agentIds: ['sql-interface'],
        version: 1,
        createdAt: '2026-10-15T00:00:00Z',
      },
    ])
    mockListAgents.mockResolvedValue([
      {
        id: 'sql-interface',
        name: 'SQL 接口 Agent',
        available: true,
        contractVersion: 'sql.generate.v1',
      },
    ])
    mockGetSqlAgentSettings.mockResolvedValue([
      {
        clientId: 'client-lingye',
        tenantId: 'tenant-default',
        modelProfileId: 'conn-deepseek',
        enabled: true,
        version: 1,
      },
    ])

    const app = createSSRApp(ModelServicesView)
    const html = await renderToString(app)

    // 页面标题与列表展示
    expect(html).toContain('模型管理')
    expect(html).toContain('新增连接')
    expect(html).toContain('DeepSeek Chat')
    expect(html).toContain('deepseek-chat')
    expect(html).toContain('Chat Completions')

    // 测试状态与启用标识
    expect(html).toContain('已通过')
    expect(html).toContain('已启用')

    // SQL Agent 绑定卡片与操作
    expect(html).toContain('SQL 接口 Agent 模型绑定')
    expect(html).toContain('灵页接口工厂')
    expect(html).toContain('tenant-default')
  })

  it('服务返回 401 或 503 时展示友好未就绪提示和重试，不包含登录表单', async () => {
    mockGetSession.mockRejectedValue(new Error('401 Unauthorized: Admin service not enabled in local mode'))
    mockListModelConnections.mockRejectedValue(new Error('401 Unauthorized'))
    mockListAdminClients.mockResolvedValue([])
    mockListAgents.mockResolvedValue([])
    mockGetSqlAgentSettings.mockResolvedValue([])

    const app = createSSRApp(ModelServicesView)
    const html = await renderToString(app)

    expect(html).toContain('服务不可用')
    expect(html).toContain('重试')
    expect(html).not.toContain('name="password"')
    expect(html).not.toContain('立即登录')
  })

  it('新建A保存中关闭并打开编辑B，迟到的A新建响应不覆写B抽屉', async () => {
    let resolveCreate: any
    const mockCreate = vi.fn().mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveCreate = resolve
        })
    )

    const descriptor = parse(readFileSync(new URL('./ModelServicesView.vue', import.meta.url), 'utf8')).descriptor
    const script = compileScript(descriptor, { id: 'model-services-view-behavior', genDefaultAs: 'component' })
    const code = transformSync(script.content, { loader: 'ts', format: 'esm' }).code.replace(/^import[\s\S]*?from ["'][^"']+["'];?\n/gm, '')

    const makeComponent = new Function(
      'context',
      `const {
        defineComponent, computed, ref, onMounted, onServerPrefetch, nextTick,
        getSession, listModelConnections, createModelConnection, updateModelConnection,
        deleteModelConnection, listAdminClients, listAgents, getSqlAgentSettings, saveSqlAgentSetting
      } = context;
      const _defineComponent = defineComponent;
      const ConnectionDrawer = {};
      const Cpu={}, Plus={}, RefreshCw={}, Search={}, CheckCircle2={}, AlertTriangle={}, ShieldAlert={}, Loader2={}, Trash2={}, Edit2={}, Bot={}, Layers={}, Save={};
      ${code};
      return component;`
    )

    const comp = makeComponent({
      ...Vue,
      getSession: vi.fn().mockResolvedValue({ username: 'dev' }),
      listModelConnections: vi.fn().mockResolvedValue([]),
      createModelConnection: mockCreate,
      updateModelConnection: vi.fn(),
      deleteModelConnection: vi.fn(),
      listAdminClients: vi.fn().mockResolvedValue([]),
      listAgents: vi.fn().mockResolvedValue([]),
      getSqlAgentSettings: vi.fn().mockResolvedValue([]),
      saveSqlAgentSetting: vi.fn(),
    })

    const state = comp.setup({}, { expose: () => {}, emit: () => {} })

    // 1. 打开新建抽屉 A
    state.openCreateDrawer()
    expect(state.drawerOpen.value).toBe(true)
    expect(state.editingConnection.value).toBeNull()

    // 2. 提交新建 A（保存处于飞行中）
    const savePromise = state.handleSaveConnection({
      name: 'Model A',
      protocol: 'chat_completions',
      baseUrl: 'https://api.a.com',
      modelId: 'model-a',
      authMode: 'none',
      outputMode: 'text',
      timeoutSec: 30,
      maxOutputTokens: 2048,
      reasoningEffort: '',
      enabled: false,
    })

    // 3. 用户在等待期间关闭了新建抽屉
    state.closeDrawer()
    expect(state.drawerOpen.value).toBe(false)

    // 4. 用户打开了模型 B 的编辑抽屉
    const modelB = {
      id: 'conn-b',
      name: 'Model B',
      protocol: 'chat_completions',
      baseUrl: 'https://api.b.com',
      modelId: 'model-b',
      authMode: 'bearer',
      outputMode: 'json_schema',
      timeoutSec: 30,
      maxOutputTokens: 4096,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: true,
      connectionTest: 'passed',
      outputTest: 'passed',
      testedAt: '2026-10-16T00:00:00Z',
      version: 1,
    }
    state.openEditDrawer(modelB as any)
    expect(state.drawerOpen.value).toBe(true)
    expect(state.editingConnection.value.id).toBe('conn-b')

    // 5. 迟到的 Model A 新建成功返回
    resolveCreate({
      id: 'conn-a-delayed',
      name: 'Model A',
      protocol: 'chat_completions',
      baseUrl: 'https://api.a.com',
      modelId: 'model-a',
      authMode: 'none',
      outputMode: 'text',
      timeoutSec: 30,
      maxOutputTokens: 2048,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: false,
      connectionTest: 'untested',
      outputTest: 'untested',
      testedAt: null,
      version: 1,
    })
    await savePromise

    // 核心契约断言：
    // Model A 迟到的保存结果绝不能覆写当前正在编辑的 Model B！
    expect(state.editingConnection.value.id).toBe('conn-b')
    expect(state.editingConnection.value.name).toBe('Model B')
  })
})
