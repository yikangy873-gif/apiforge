import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import { h } from 'vue'
import type { App, Datasource, Endpoint } from '../types'

const pushMock = vi.fn()
let capturedLeaveGuard: ((to: any) => Promise<boolean | void>) | null = null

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
  onBeforeRouteLeave: vi.fn((guard) => {
    capturedLeaveGuard = guard
  }),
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
    deleteEndpoint: vi.fn(async () => {}),
    listRevisions: vi.fn(async () => []),
    analyzeSql: vi.fn(async () => ({ status: 'valid', statements: [] })),
  }
})

import EditorView from './EditorView.vue'
import * as api from '../api/client'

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

describe('EditorView Groovy execution mode', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    capturedLeaveGuard = null
    vi.mocked(api.getApp).mockResolvedValue({ ...mockApp })
    vi.mocked(api.listDatasources).mockResolvedValue(mockDatasources.map((d) => ({ ...d })))
    vi.mocked(api.getEndpoint).mockResolvedValue({ ...baseEndpoint })
    vi.mocked(api.deleteEndpoint).mockResolvedValue()
  })

  afterEach(() => {
    while (cleanups.length) {
      cleanups.pop()?.()
    }
    vi.unstubAllGlobals()
  })

  it('preserves params when pending automatic SQL synchronization fires after switching', async () => {
    const { state } = await mountEditor()
    await state.load()
    state.form.params = [{ name: 'kept', type: 'string', required: false }]
    state.autoSyncSql = true
    state.form.sql = 'SELECT :id'
    await Vue.nextTick()
    state.chooseExecution(true)
    await new Promise(resolve => setTimeout(resolve, 450))
    expect(state.form.sql).toBe('')
    expect(state.form.params[0].name).toBe('kept')
    state.handleApplySqlAgent({ sql: 'SELECT 99', params: [] })
    expect(state.form.sql).toBe('')
  })

  it('discards a pending SQL analysis response after switching', async () => {
    const { state } = await mountEditor()
    await state.load()
    let resolve!: (value: any) => void
    vi.mocked(api.analyzeSql).mockImplementationOnce(() => new Promise(done => { resolve = done }))
    const pending = state.runSqlCheck()
    state.chooseExecution(true)
    resolve({ status: 'valid', statements: [], diagnostics: [] })
    await pending
    expect(state.analysis).toBe(null)
    expect(state.analysisBusy).toBe(false)
  })

  it('loads saved Groovy into the parameter tab and never restores another endpoint SQL', async () => {
    const { state } = await mountEditor()
    await state.load()
    state.chooseExecution(true)
    state.rightCardTab = 'response'
    state.fill({ ...baseEndpoint, id: 'ep-2', sql: '', responseScript: 'return [ok: true]' })
    expect(state.onlyGroovy).toBe(true)
    expect(state.rightCardTab).toBe('params')
    state.chooseExecution(false)
    expect(state.form.sql).toBe('')
  })

  it('requires explicit SQL or a Groovy script and prevents mode changes while busy', async () => {
    const { state } = await mountEditor()
    await state.load()
    state.form.sql = ''
    state.form.responseScript = 'return [ok: true]'
    expect(state.configErrors(state.form, true)).toContain('填写 SQL')
    state.busy = 'test'
    state.chooseExecution(true)
    expect(state.onlyGroovy).toBe(false)
    state.busy = ''
    state.chooseExecution(true)
    state.form.responseScript = ''
    expect(state.configErrors(state.form, true)).toContain('填写 Groovy 脚本')
  })
})
