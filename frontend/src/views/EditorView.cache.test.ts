import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import { h } from 'vue'
import type { App, Datasource, Endpoint } from '../types'

const pushMock = vi.fn()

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
    push: pushMock,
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

const publishedEndpoint: Endpoint = {
  id: 'ep-1',
  appId: 'app-1',
  mode: 'script',
  name: '查询订单',
  path: '/orders/query',
  pathMode: 'prefixed',
  successHttpStatus: 200,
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
  published: true,
  publishedRevisionId: 'rev-current',
  publishedRevisionNumber: 3,
  rowVersion: 7,
  createdAt: '',
  updatedAt: '',
}

const draftEndpoint: Endpoint = {
  ...publishedEndpoint,
  published: false,
  publishedRevisionId: undefined,
  publishedRevisionNumber: undefined,
}

vi.mock('../api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api/client')>()
  return {
    ...actual,
    getApp: vi.fn(async () => ({ ...mockApp })),
    listDatasources: vi.fn(async () => mockDatasources.map((d) => ({ ...d }))),
    getEndpoint: vi.fn(async () => ({ ...publishedEndpoint })),
    deleteEndpoint: vi.fn(async () => {}),
    listRevisions: vi.fn(async () => []),
    analyzeSql: vi.fn(async () => ({ status: 'valid', statements: [] })),
    refreshEndpointCache: vi.fn(async () => ({
      cacheReady: true,
      requestPath: '/api/open/core_app/orders/query',
      message: '接口缓存已刷新',
    })),
  }
})

import EditorView from './EditorView.vue'
import * as api from '../api/client'
import { ApiError } from '../api/client'

const renderer = Vue.createRenderer<any, any>({
  createElement: () => ({}),
  createText: () => ({}),
  createComment: () => ({}),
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
  await Promise.resolve()
  await Vue.nextTick()
  await Promise.resolve()
  await Vue.nextTick()
  const state = vnode?.component?.setupState || exposed
  return { state, unmount: () => app.unmount() }
}

describe('EditorView 已发布接口共享缓存刷新管理入口', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.getApp).mockResolvedValue({ ...mockApp })
    vi.mocked(api.listDatasources).mockResolvedValue(mockDatasources.map((d) => ({ ...d })))
    vi.mocked(api.getEndpoint).mockResolvedValue({ ...publishedEndpoint })
    vi.mocked(api.refreshEndpointCache).mockResolvedValue({
      cacheReady: true,
      requestPath: '/api/open/core_app/orders/query',
      message: '接口缓存已刷新',
    })
  })

  afterEach(() => {
    while (cleanups.length) {
      cleanups.pop()?.()
    }
    vi.unstubAllGlobals()
  })

  it('已发布接口提供刷新缓存能力，支持调用 refreshEndpointCache 并展示成功反馈', async () => {
    const { state } = await mountEditor()
    expect(state.endpoint?.published).toBe(true)
    expect(state.refreshCacheBusy).toBe(false)

    await state.refreshCache()

    expect(api.refreshEndpointCache).toHaveBeenCalledWith('app-1', 'ep-1')
    expect(state.refreshCacheBusy).toBe(false)
    expect(state.notice).toContain('接口缓存已刷新')
  })

  it('未发布接口不执行刷新缓存且不触发 refreshEndpointCache', async () => {
    vi.mocked(api.getEndpoint).mockResolvedValue({ ...draftEndpoint })
    const { state } = await mountEditor()
    expect(state.endpoint?.published).toBe(false)

    await state.refreshCache?.()
    expect(api.refreshEndpointCache).not.toHaveBeenCalled()
  })

  it('刷新缓存遇到 503 或失败时提示错误，重置忙状态，不影响现有草稿及版本状态', async () => {
    vi.mocked(api.refreshEndpointCache).mockRejectedValueOnce(
      new ApiError('已发布接口缓存未启用', 503, { code: 'ROUTE_CACHE_UNAVAILABLE' })
    )
    const { state } = await mountEditor()
    expect(state.endpoint?.published).toBe(true)

    await state.refreshCache()

    expect(state.refreshCacheBusy).toBe(false)
    expect(state.cacheError).toContain('已发布接口缓存未启用')
    expect(state.endpoint?.published).toBe(true)
    expect(state.endpoint?.revisionId).toBe('rev-current')
  })

  it('当其他操作（如 save/publish/test）进行时，刷新缓存处于禁用状态，不重复调用', async () => {
    const { state } = await mountEditor()
    state.busy = 'save'

    await state.refreshCache()
    expect(api.refreshEndpointCache).not.toHaveBeenCalled()
  })
})
