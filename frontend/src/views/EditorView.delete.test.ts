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

describe('EditorView 接口删除冻结契约、状态保护与离开守卫', () => {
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

  it('remove() 先冻结目标与会话，确认文案说明不可撤销、历史版本配置将被移除与日志保留', async () => {
    const { state } = await mountEditor()
    await state.load()

    const removePromise = state.remove()
    await Promise.resolve()
    await Vue.nextTick()

    // 检查确认弹窗文案
    expect(state.confirmMessage).toContain('查询订单')
    expect(state.confirmMessage).toContain('POST /orders/query')
    expect(state.confirmMessage).toContain('不可撤销')
    expect(state.confirmMessage).toContain('历史版本配置将被移除')
    expect(state.confirmMessage).toContain('历史调用日志将保留')

    // 取消确认
    state.answerConfirm(false)
    await removePromise

    expect(api.deleteEndpoint).not.toHaveBeenCalled()
  })

  it('确认删除执行时调用冻结目标，显式设置 busy=delete 且阻止第二次重复 remove 发起请求', async () => {
    const { state } = await mountEditor()
    await state.load()

    let resolveDelete!: () => void
    vi.mocked(api.deleteEndpoint).mockImplementationOnce(() => new Promise((resolve) => {
      resolveDelete = resolve
    }))

    const removePromise = state.remove()
    await Promise.resolve()
    await Vue.nextTick()

    // 确认删除
    state.answerConfirm(true)
    await Promise.resolve()
    await Vue.nextTick()

    // 显式断言 pending 时 busy 状态被置为 'delete'
    expect(state.busy).toBe('delete')
    expect(api.deleteEndpoint).toHaveBeenCalledWith('app-1', 'ep-1')

    // 第二次调用 remove() 应被 busy 拦截，不再次发 DELETE
    await state.remove()
    expect(api.deleteEndpoint).toHaveBeenCalledTimes(1)

    resolveDelete()
    await removePromise
    await Vue.nextTick()

    expect(state.busy).toBe('')
    expect(pushMock).toHaveBeenCalledWith('/apps/app-1')
  })

  it('删除失败时打开现有 errorModalOpen 并展示错误，不跳转离开', async () => {
    const { state } = await mountEditor()
    await state.load()

    vi.mocked(api.deleteEndpoint).mockRejectedValueOnce(new Error('删除接口失败：接口锁定中'))

    const removePromise = state.remove()
    await Promise.resolve()
    await Vue.nextTick()

    state.answerConfirm(true)
    await removePromise
    await Vue.nextTick()

    expect(state.errors).toEqual(['删除接口失败：接口锁定中'])
    expect(state.errorModalOpen).toBe(true)
    expect(pushMock).not.toHaveBeenCalled()
    expect(state.busy).toBe('')
  })

  it('真实迟到确认测试：在确认弹窗等待期间切换接口或页面，即使随后点击确认也不发 DELETE', async () => {
    const { state } = await mountEditor()
    await state.load()

    const removePromise = state.remove()
    await Promise.resolve()
    await Vue.nextTick()

    expect(state.confirmMessage).toContain('查询订单')

    // 用户在确认框弹出期间切换到了另一个接口，触发了新的 load（session 递增）
    vi.mocked(api.getEndpoint).mockResolvedValueOnce({
      ...baseEndpoint,
      id: 'ep-2',
      name: '创建订单',
      path: '/orders/create',
    })
    await state.load()
    await Vue.nextTick()

    // 随后旧确认被点击
    state.answerConfirm(true)
    await removePromise
    await Vue.nextTick()

    // 校验：因为 session 已变，不能对旧目标发 DELETE！
    expect(api.deleteEndpoint).not.toHaveBeenCalled()
  })

  it('捕获真实 leave guard：删除成功后正常离开不触发未保存确认，有未保存修改未删除时正常拦截', async () => {
    const { state } = await mountEditor()
    await state.load()
    expect(capturedLeaveGuard).not.toBeNull()

    // 1. 制造未保存修改：显式断言 dirty === true（不使用回退）
    state.form.sql = 'SELECT 999 AS dirty_sql'
    await Vue.nextTick()
    expect(state.dirty).toBe(true)

    // 此时若尝试离开，触发未保存确认
    const leavePromise1 = capturedLeaveGuard!({ path: '/apps/app-1' })
    await Promise.resolve()
    await Vue.nextTick()
    expect(state.confirmMessage).toContain('有未保存修改')
    state.answerConfirm(false)
    const canLeave1 = await leavePromise1
    expect(canLeave1).toBe(false)

    // 2. 执行删除成功
    const removePromise = state.remove()
    await Promise.resolve()
    await Vue.nextTick()
    state.answerConfirm(true)
    await removePromise
    await Vue.nextTick()

    // 删除成功后 dirty 被重置为 false
    expect(state.dirty).toBe(false)

    // 再次离开时，真实路由守卫直接放行，不弹未保存修改确认
    const canLeave2 = await capturedLeaveGuard!({ path: '/apps/app-1' })
    expect(canLeave2).toBe(true)
  })
})
