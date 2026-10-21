import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import { h } from 'vue'
import type { App, Datasource, Endpoint } from '../types'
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
  publishedContract: {
    revisionId: 'rev-current',
    revisionNumber: 3,
    method: 'POST',
    path: '/orders/query',
    contentType: 'application/json',
    jsonExample: '{"orderId":1}',
    params: [],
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
    listRevisions: vi.fn(async () => []),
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

describe('EditorView 文档 curl 地址 origin', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.getApp).mockResolvedValue({ ...mockApp })
    vi.mocked(api.listDatasources).mockResolvedValue(mockDatasources.map((d) => ({ ...d })))
    vi.mocked(api.getEndpoint).mockResolvedValue({ ...baseEndpoint })
  })

  afterEach(() => {
    while (cleanups.length) {
      cleanups.pop()?.()
    }
    vi.unstubAllGlobals()
  })

  it('已发布地址为 https 公开地址时 curl 以该 origin 开头，且草稿与已发布两种文档模式一致', async () => {
    const vm = await mountEditor()
    expect(vm.publishedAddress).toBe('POST https://api.example.com:18443/api/open/core_app/orders/query')
    // 默认草稿模式
    expect(vm.docMode).toBe('draft')
    expect(vm.docCurl).toContain("curl -X POST 'https://api.example.com:18443/api/open/core_app/orders/query'")
    // 切换到已发布模式
    vm.docMode = 'published'
    expect(vm.docCurl).toContain("curl -X POST 'https://api.example.com:18443/api/open/core_app/orders/query'")
  })

  it('未发布或无公开地址时 curl 回退到 window.location.origin', async () => {
    vi.mocked(api.getEndpoint).mockResolvedValueOnce({
      ...baseEndpoint,
      published: false,
      publishedRevisionId: null,
      publishedRevisionNumber: null,
      callUrl: null,
    })
    const vm = await mountEditor()
    expect(vm.publishedAddress).toBe('')
    expect(vm.docCurl).toContain("curl -X POST 'http://127.0.0.1:5173/api/open/core_app/orders/query'")
  })
})
