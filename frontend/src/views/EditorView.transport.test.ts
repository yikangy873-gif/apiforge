import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import { h } from 'vue'
import type { App, Datasource, Endpoint, InfraTransportInfo } from '../types'
import * as api from '../api/client'
import EditorView from './EditorView.vue'

const routeState = {
  name: 'endpoint-edit',
  path: '/apps/app-1/endpoints/ep-1',
  fullPath: '/apps/app-1/endpoints/ep-1',
  params: { appId: 'app-1', endpointId: 'ep-1' },
  query: {},
}

vi.mock('vue-router', () => ({
  RouterLink: { name: 'RouterLink', setup: (_p: any, { slots }: any) => () => slots.default?.() },
  useRoute: () => routeState,
  useRouter: () => ({
    push: vi.fn(),
    replace: vi.fn(),
  }),
  onBeforeRouteLeave: vi.fn(),
  onBeforeRouteUpdate: vi.fn(),
}))

const mockApp: App = {
  id: 'app-1',
  name: '核心应用',
  code: 'core_app',
  endpointCount: 1,
  rowVersion: 2,
  createdAt: '2026-10-01T00:00:00Z',
  updatedAt: '2026-10-15T00:00:00Z',
}

const mockDatasources: Datasource[] = [
  {
    id: 'ds-1',
    name: '主库',
    dbType: 'postgresql',
    host: '127.0.0.1',
    port: 5432,
    database: 'core',
    schema: 'public',
    username: 'postgres',
    options: '',
    rowVersion: 1,
    status: 'connected',
    references: [],
    createdAt: '',
    updatedAt: '',
  },
]

const baseEndpoint: Endpoint = {
  id: 'ep-1',
  appId: 'app-1',
  mode: 'script',
  name: '查询订单',
  path: '/orders/query',
  pathMode: 'prefixed',
  successHttpStatus: 200,
  transport: 'https',
  method: 'POST',
  datasourceId: 'ds-1',
  contentType: 'application/json',
  jsonExample: '{"orderId":1}',
  params: [],
  sql: 'SELECT 1 AS ok',
  timeoutSec: 5,
  maxReturnRows: 100,
  maxAffectedRows: 1,
  responseEncoding: 'structured',
  responseShape: 'array',
  responseTemplate: '',
  responseScript: '',
  testStatus: 'passed',
  testedStamp: null,
  outputFields: ['ok'],
  lastTest: null,
  revisionId: 'rev-current',
  revisionNumber: 3,
  rowVersion: 7,
  published: true,
  publishedRevisionId: 'rev-current',
  publishedRevisionNumber: 3,
  callUrl: 'POST https://api.example.com:18443/api/open/core_app/orders/query',
  callUrls: [
    'POST https://api.example.com:18443/api/open/core_app/orders/query',
    'POST http://127.0.0.1:18080/api/open/core_app/orders/query',
  ],
  publishedContract: {
    revisionId: 'rev-current',
    revisionNumber: 3,
    method: 'POST',
    path: '/orders/query',
    contentType: 'application/json',
    jsonExample: '{"orderId":1}',
    params: [],
    transport: 'both',
  },
  createdAt: '',
  updatedAt: '',
}

vi.mock('../api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api/client')>()
  return {
    ...actual,
    getApp: vi.fn(async () => ({ ...mockApp })),
    listDatasources: vi.fn(async () => mockDatasources.map((d) => ({ ...d }))),
    getEndpoint: vi.fn(async () => ({ ...baseEndpoint })),
    createEndpoint: vi.fn(async (_appId, body) => ({ ...baseEndpoint, ...body })),
    updateEndpoint: vi.fn(async (_appId, _id, body) => ({ ...baseEndpoint, ...body })),
    listRevisions: vi.fn(async () => []),
    fetchTransportInfo: vi.fn(async () => null),
    publishEndpoint: vi.fn(async () => ({ ok: true })),
    analyzeSql: vi.fn(async () => ({ status: 'valid', statements: [] })),
  }
})

const renderer = Vue.createRenderer({
  createElement: () => ({}),
  createComment: () => ({}),
  createText: () => ({}),
  insert: () => {},
  remove: () => {},
  setText: () => {},
  setElementText: () => {},
  patchProp: () => {},
  parentNode: () => null,
  nextSibling: () => null,
})

let cleanups: Array<() => void> = []

async function mountEditor() {
  vi.stubGlobal('window', {
    location: { origin: 'http://127.0.0.1:5173' },
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
  })
  if (!(EditorView as any).render) {
    ;(EditorView as any).render = () => h('div')
  }
  let exposed: any
  let vnode: any
  const app = renderer.createApp({
    setup() {
      return () => {
        vnode = h(EditorView, {
          ref: (el: any) => {
            exposed = el
          },
        })
        return vnode
      }
    },
  })
  app.provide(Vue.ssrContextKey, { modules: new Set() })
  app.mount({})
  cleanups.push(() => app.unmount())
  await new Promise((r) => setTimeout(r, 20))
  return vnode?.component?.setupState || exposed
}

describe('EditorView 发布协议与双地址逻辑', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    routeState.name = 'endpoint-edit'
    routeState.path = '/apps/app-1/endpoints/ep-1'
    routeState.fullPath = '/apps/app-1/endpoints/ep-1'
    routeState.params = { appId: 'app-1', endpointId: 'ep-1' }
    vi.mocked(api.getApp).mockResolvedValue({ ...mockApp })
    vi.mocked(api.listDatasources).mockResolvedValue(mockDatasources.map((d) => ({ ...d })))
    vi.mocked(api.getEndpoint).mockResolvedValue({ ...baseEndpoint })
    vi.mocked(api.fetchTransportInfo).mockResolvedValue(null)
  })

  afterEach(() => {
    while (cleanups.length) {
      cleanups.pop()?.()
    }
    vi.unstubAllGlobals()
  })

  it('新建接口默认发布协议为 HTTPS（默认）', async () => {
    routeState.name = 'endpoint-new'
    routeState.path = '/apps/app-1/endpoints/new'
    routeState.fullPath = '/apps/app-1/endpoints/new'
    routeState.params = { appId: 'app-1', endpointId: '' }

    const vm = await mountEditor()
    expect(vm.form.transport).toBe('https')
  })

  it('切换发布协议后保存，请求体带上所选 transport', async () => {
    const vm = await mountEditor()
    expect(vm.form.transport).toBe('https')

    // 切换为 http 并保存
    vm.form.transport = 'http'
    const p1 = vm.save()
    await Promise.resolve()
    await Promise.resolve()
    if (vm.confirmMessage) vm.answerConfirm(false)
    await p1

    expect(api.updateEndpoint).toHaveBeenCalled()
    const lastCall = vi.mocked(api.updateEndpoint).mock.calls[0]
    expect(lastCall[2].transport).toBe('http')

    // 切换为 both 并保存
    vi.mocked(api.updateEndpoint).mockClear()
    vm.form.transport = 'both'
    const p2 = vm.save()
    await Promise.resolve()
    await Promise.resolve()
    if (vm.confirmMessage) vm.answerConfirm(false)
    await p2

    const bothCall = vi.mocked(api.updateEndpoint).mock.calls[0]
    expect(bothCall[2].transport).toBe('both')
  })

  it('端口未启用提示的显示与隐藏：接口不可用时静默不提示，所选端口关闭时展示提示', async () => {
    // 1. 接口返回 null 时不提示
    vi.mocked(api.fetchTransportInfo).mockResolvedValueOnce(null)
    let vm = await mountEditor()
    expect(vm.transportWarning).toBeNull()

    // 2. HTTPS 关闭，HTTP 启用
    cleanups.pop()?.()
    const transportWithHttpsDisabled: InfraTransportInfo = {
      https: { enabled: false, port: null, baseUrl: null },
      http: { enabled: true, port: 18080, baseUrl: 'http://api.example.com:18080' },
    }
    vi.mocked(api.fetchTransportInfo).mockResolvedValue(transportWithHttpsDisabled)
    vm = await mountEditor()

    // 默认选 https -> 提示对外 HTTPS 端口未启用
    vm.form.transport = 'https'
    expect(vm.transportWarning).toContain('对外 HTTPS 端口未启用')

    // 切换到 http（已启用）-> 提示消失
    vm.form.transport = 'http'
    expect(vm.transportWarning).toBeNull()

    // 切换到 both（一个未启用）-> 提示 HTTPS 端口未启用
    vm.form.transport = 'both'
    expect(vm.transportWarning).toContain('对外 HTTPS 端口未启用')

    // 3. HTTPS 和 HTTP 均关闭
    vm.transportInfo = {
      https: { enabled: false, port: null, baseUrl: null },
      http: { enabled: false, port: null, baseUrl: null },
    }
    vm.form.transport = 'both'
    expect(vm.transportWarning).toContain('对外 HTTPS 与 HTTP 端口均未启用')

    // 4. 两者均启用
    vm.transportInfo = {
      https: { enabled: true, port: 18443, baseUrl: 'https://api.example.com' },
      http: { enabled: true, port: 18080, baseUrl: 'http://api.example.com:18080' },
    }
    vm.form.transport = 'both'
    expect(vm.transportWarning).toBeNull()
  })

  it('callUrls 多于一条时展示两条地址，curl origin 取第一条地址', async () => {
    const vm = await mountEditor()
    expect(vm.publishedAddresses.length).toBe(2)
    expect(vm.publishedAddresses[0]).toBe('POST https://api.example.com:18443/api/open/core_app/orders/query')
    expect(vm.publishedAddresses[1]).toBe('POST http://127.0.0.1:18080/api/open/core_app/orders/query')

    // docCurl origin 仍取第一条地址
    expect(vm.docCurl).toContain("curl -X POST 'https://api.example.com:18443/api/open/core_app/orders/query'")
  })

  it('已保存修订就是线上版本时禁用发布，快捷入口也不再重复发布', async () => {
    vi.mocked(api.getEndpoint).mockResolvedValue({ ...baseEndpoint, testedRevisionId: 'rev-current' })
    const vm = await mountEditor()
    expect(vm.testedSaved).toBe(true)
    expect(vm.alreadyLive).toBe(true)
    await vm.runPrimaryAction()
    await vm.publish()
    expect(api.publishEndpoint).not.toHaveBeenCalled()
    expect(vm.notice).toContain('当前版本已是线上版本')
  })

  it('已保存修订尚未上线时保持可发布', async () => {
    vi.mocked(api.getEndpoint).mockResolvedValue({ ...baseEndpoint, revisionId: 'rev-next', testedRevisionId: 'rev-next', publishedRevisionId: 'rev-current' })
    const vm = await mountEditor()
    expect(vm.alreadyLive).toBe(false)
  })

  it('formatTransport 正确格式化快照协议并在缺失时兜底为 HTTPS', async () => {
    const vm = await mountEditor()
    expect(vm.formatTransport('https')).toBe('HTTPS')
    expect(vm.formatTransport('http')).toBe('HTTP')
    expect(vm.formatTransport('both')).toBe('HTTPS 和 HTTP')
    expect(vm.formatTransport(null)).toBe('HTTPS')
    expect(vm.formatTransport(undefined)).toBe('HTTPS')
  })
})
