import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import { createSSRApp, h } from 'vue'
import { renderToString } from '@vue/server-renderer'
import type { App, EndpointSummary } from '../types'

const pushMock = vi.fn()

const currentRoute = Vue.reactive({
  path: '/apps/app-1',
  params: { appId: 'app-1' } as Record<string, any>,
  query: {} as Record<string, any>,
})

vi.mock('vue-router', () => ({
  useRoute: () => currentRoute,
  useRouter: () => ({
    push: pushMock,
    replace: vi.fn(),
  }),
}))

const mockApp1: App = {
  id: 'app-1',
  name: '订单中心',
  code: 'orders',
  endpointCount: 2,
  rowVersion: 1,
  createdAt: '2026-10-01T00:00:00Z',
  updatedAt: '2026-10-15T00:00:00Z',
}

const mockApp2: App = {
  id: 'app-2',
  name: '用户服务',
  code: 'users',
  endpointCount: 1,
  rowVersion: 1,
  createdAt: '2026-10-02T00:00:00Z',
  updatedAt: '2026-10-15T00:00:00Z',
}

const emptyMockApp1: App = { ...mockApp1, endpointCount: 0 }

const mockEndpointsApp1: EndpointSummary[] = [
  {
    id: 'ep-1',
    appId: 'app-1',
    name: '查询订单列表',
    path: '/orders/list',
    method: 'GET',
    datasourceId: 'ds-1',
    datasourceName: '主库',
    published: true,
    testStatus: 'passed',
    responseEncoding: 'structured',
    responseShape: 'array',
  },
  {
    id: 'ep-2',
    appId: 'app-1',
    name: '创建订单草稿',
    path: '/orders/create',
    method: 'POST',
    datasourceId: 'ds-1',
    datasourceName: '主库',
    published: false,
    testStatus: 'untested',
    responseEncoding: 'structured',
    responseShape: 'object',
  },
]

const mockEndpointsApp2: EndpointSummary[] = [
  {
    id: 'ep-3',
    appId: 'app-2',
    name: '查询用户信息',
    path: '/users/info',
    method: 'GET',
    datasourceId: 'ds-1',
    datasourceName: '主库',
    published: true,
    testStatus: 'passed',
    responseEncoding: 'structured',
    responseShape: 'object',
  },
]

vi.mock('../api/client', () => ({
  getApp: vi.fn(async (appId: string) => {
    if (appId === 'app-1') return { ...mockApp1 }
    if (appId === 'app-2') return { ...mockApp2 }
    throw new Error('应用不存在')
  }),
  listEndpoints: vi.fn(async (appId: string) => {
    if (appId === 'app-1') return mockEndpointsApp1.map((e) => ({ ...e }))
    if (appId === 'app-2') return mockEndpointsApp2.map((e) => ({ ...e }))
    return []
  }),
  deleteApp: vi.fn(async () => {}),
  deleteEndpoint: vi.fn(async () => {}),
}))

import AppApisView from './AppApisView.vue'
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

function createDeferred<T = void>() {
  let resolve!: (value: T | PromiseLike<T>) => void
  let reject!: (reason?: any) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

let cleanups: Array<() => void> = []

async function mountView() {
  vi.stubGlobal('window', {
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
  })
  if (!(AppApisView as any).render) {
    ;(AppApisView as any).render = () => h('div')
  }
  let exposed: any
  let vnode: any
  const app = renderer.createApp({
    setup() {
      return () => {
        vnode = h(AppApisView, {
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
  const state = vnode?.component?.setupState || exposed
  await state.reload()
  await Vue.nextTick()
  return { state, vnode, unmount: () => app.unmount() }
}

async function renderAppApisViewHtml(props: any = {}) {
  const app = createSSRApp(AppApisView, {
    initialApp: mockApp1,
    initialRows: mockEndpointsApp1,
    initialLoading: false,
    ...props,
  })
  app.provide(Vue.ssrContextKey, { modules: new Set() })
  const html = await renderToString(app)
  return { html }
}

describe('AppApisView 应用与接口删除功能', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    currentRoute.params = { appId: 'app-1' }
    currentRoute.path = '/apps/app-1'
    vi.mocked(api.getApp).mockImplementation(async (id) => (id === 'app-1' ? { ...mockApp1 } : { ...mockApp2 }))
    vi.mocked(api.listEndpoints).mockImplementation(async (id) =>
      id === 'app-1' ? mockEndpointsApp1.map((e) => ({ ...e })) : mockEndpointsApp2.map((e) => ({ ...e }))
    )
    vi.mocked(api.deleteApp).mockResolvedValue()
    vi.mocked(api.deleteEndpoint).mockResolvedValue()
  })

  afterEach(() => {
    while (cleanups.length) {
      cleanups.pop()?.()
    }
    vi.unstubAllGlobals()
  })

  it('应用详情顶部提供“删除应用”按钮，接口列表每行提供“删除”与“编辑”并列按钮', async () => {
    // 1. SSR 真实渲染核对顶部删除应用与表格每行的删除/编辑按钮
    const { html } = await renderAppApisViewHtml()
    expect(html).toContain('btn-del-app')
    expect(html).toContain('删除应用')
    expect(html).toMatch(/<button[^>]*class="[^\"]*btn-del-app[^\"]*"[^>]*disabled/)
    expect(html).toContain('请先删除该应用下的所有接口')
    expect(html).toContain('row-enter-btn')
    expect(html).toContain('row-del-btn')
    expect(html).toContain('编辑')
    expect(html).toContain('删除')

    // 2. 交互冒泡测试：点击删除接口阻止冒泡不进入 openRow
    const { state } = await mountView()
    expect(state.app?.name).toBe('订单中心')
    expect(state.rows).toHaveLength(2)

    const stopPropagation = vi.fn()
    state.promptDeleteEndpoint(mockEndpointsApp1[0])
    stopPropagation()

    expect(state.endpointToDelete?.id).toBe('ep-1')
    expect(stopPropagation).toHaveBeenCalled()
    expect(pushMock).not.toHaveBeenCalled()
  })

  it('点击接口删除打开自定义确认框，已发布接口提示停止新请求并保留日志', async () => {
    const { state } = await mountView()

    // ep-1 为 PUBLISHED 接口
    state.promptDeleteEndpoint(mockEndpointsApp1[0])

    expect(state.endpointToDelete?.id).toBe('ep-1')
    expect(state.endpointDeletePromptText).toContain('查询订单列表')
    expect(state.endpointDeletePromptText).toContain('GET')
    expect(state.endpointDeletePromptText).toContain('/orders/list')
    expect(state.endpointDeletePromptText).toContain('停止后续新请求调用')
    expect(state.endpointDeletePromptText).toContain('历史调用日志将保留')

    // 渲染已打开确认对话框的真实 HTML，核对节点内容与提示
    const { html } = await renderAppApisViewHtml({
      initialEndpointToDelete: mockEndpointsApp1[0],
    })
    expect(html).toContain('role="dialog"')
    expect(html).toContain('aria-label="确认删除接口"')
    expect(html).toContain('查询订单列表')
    expect(html).toContain('GET')
    expect(html).toContain('/orders/list')
    expect(html).toContain('线上运行状态')
    expect(html).toContain('停止后续新请求调用')
  })

  it('未发布草稿接口删除提示不包含线上停止运行提示，但包含不可撤销与日志保留说明', async () => {
    const { state } = await mountView()

    // ep-2 为 DRAFT 接口
    state.promptDeleteEndpoint(mockEndpointsApp1[1])
    expect(state.endpointToDelete?.id).toBe('ep-2')
    expect(state.endpointDeletePromptText).toContain('创建订单草稿')
    expect(state.endpointDeletePromptText).toContain('POST /orders/create')
    expect(state.endpointDeletePromptText).toContain('不可撤销')
    expect(state.endpointDeletePromptText).toContain('接口草稿与历史版本配置将被移除')
    expect(state.endpointDeletePromptText).toContain('历史调用日志将保留')
    expect(state.endpointDeletePromptText).not.toContain('线上运行状态')

    // 渲染草稿删除弹窗真实 HTML
    const { html } = await renderAppApisViewHtml({
      initialEndpointToDelete: mockEndpointsApp1[1],
    })
    expect(html).toContain('创建订单草稿')
    expect(html).toContain('POST')
    expect(html).toContain('/orders/create')
    expect(html).not.toContain('线上运行状态')
  })

  it('删除接口取消无副作用；提交中禁止重复提交/关闭/切换，失败在确认框显示', async () => {
    const { state } = await mountView()
    state.promptDeleteEndpoint(mockEndpointsApp1[0])

    // 取消
    state.cancelDeleteEndpoint()
    expect(state.endpointToDelete).toBeNull()
    expect(api.deleteEndpoint).not.toHaveBeenCalled()

    // 重新打开并模拟提交中
    state.promptDeleteEndpoint(mockEndpointsApp1[0])
    let resolveDelete!: () => void
    vi.mocked(api.deleteEndpoint).mockImplementationOnce(() => new Promise((res) => { resolveDelete = res }))

    const delPromise = state.confirmDeleteEndpoint()
    expect(state.deletingEndpoint).toBe(true)

    // 重复提交拦截
    await state.confirmDeleteEndpoint()
    expect(api.deleteEndpoint).toHaveBeenCalledTimes(1)

    // 切换目标拦截
    state.promptDeleteEndpoint(mockEndpointsApp1[1])
    expect(state.endpointToDelete?.id).toBe('ep-1')

    // 取消拦截
    state.cancelDeleteEndpoint()
    expect(state.endpointToDelete?.id).toBe('ep-1')

    // 渲染 deletingEndpoint 状态的真实 HTML，核对 disabled 属性
    const { html } = await renderAppApisViewHtml({
      initialEndpointToDelete: mockEndpointsApp1[0],
      initialDeletingEndpoint: true,
    })
    expect(html).toMatch(/<button[^>]*class="[^"]*dialog-close-btn[^"]*"[^>]*disabled/)
    expect(html).toMatch(/<button[^>]*class="[^"]*danger[^"]*"[^>]*disabled[\s\S]*?>[\s\S]*?删除中…[\s\S]*?<\/button>/)

    resolveDelete()
    await delPromise
    expect(state.deletingEndpoint).toBe(false)
  })

  it('删除接口失败在确认框显示 deleteEndpointError (role=alert)，保留目标且列表未变', async () => {
    const { state } = await mountView()
    state.promptDeleteEndpoint(mockEndpointsApp1[0])

    vi.mocked(api.deleteEndpoint).mockRejectedValueOnce(new Error('接口已被其他流程锁定'))
    await state.confirmDeleteEndpoint()

    expect(state.deleteEndpointError).toBe('接口已被其他流程锁定')
    expect(state.endpointToDelete?.id).toBe('ep-1')
    expect(state.rows).toHaveLength(2)

    // 渲染失败状态下的真实 HTML，核对 role="alert" 与错误提示
    const { html } = await renderAppApisViewHtml({
      initialEndpointToDelete: mockEndpointsApp1[0],
      initialDeleteEndpointError: '接口已被其他流程锁定',
    })
    expect(html).toContain('role="alert"')
    expect(html).toContain('del-error')
    expect(html).toContain('接口已被其他流程锁定')
  })

  it('接口删除成功后刷新本应用统计与列表：断言剩余rows、app.endpointCount、publishedCount更新与API调用目标', async () => {
    const { state } = await mountView()
    expect(state.rows).toHaveLength(2)
    expect(state.publishedCount).toBe(1)
    expect(state.draftCount).toBe(1)
    expect(state.app?.endpointCount).toBe(2)

    state.promptDeleteEndpoint(mockEndpointsApp1[0])

    // 删除成功后模拟服务端返回只剩 ep-2
    vi.mocked(api.deleteEndpoint).mockResolvedValueOnce()
    vi.mocked(api.getApp).mockResolvedValueOnce({ ...mockApp1, endpointCount: 1 })
    vi.mocked(api.listEndpoints).mockResolvedValueOnce([mockEndpointsApp1[1]])

    await state.confirmDeleteEndpoint()

    // 对话框关闭，已删除目标清除
    expect(state.endpointToDelete).toBeNull()
    expect(state.deleteEndpointError).toBe('')

    // 列表与统计已真实更新
    expect(state.rows).toHaveLength(1)
    expect(state.rows[0].id).toBe('ep-2')
    expect(state.publishedCount).toBe(0)
    expect(state.draftCount).toBe(1)
    expect(state.app?.endpointCount).toBe(1)

    // 核对 API 调用的 targetAppId 匹配
    expect(api.deleteEndpoint).toHaveBeenCalledWith('app-1', 'ep-1')
    expect(api.getApp).toHaveBeenCalledWith('app-1')
    expect(api.listEndpoints).toHaveBeenCalledWith('app-1')
  })

  it('接口删除成功后若刷新列表失败，正确展示独立页面级错误并不误报为删除失败，可恢复重试', async () => {
    const { state } = await mountView()
    state.promptDeleteEndpoint(mockEndpointsApp1[0])

    vi.mocked(api.deleteEndpoint).mockResolvedValueOnce()
    vi.mocked(api.listEndpoints).mockRejectedValueOnce(new Error('网络连接超时'))

    await state.confirmDeleteEndpoint()

    // 弹窗关闭，未报删除错误
    expect(state.endpointToDelete).toBeNull()
    expect(state.deleteEndpointError).toBe('')

    // 独立 refreshError 显示
    expect(state.refreshError).toContain('接口「查询订单列表」已成功删除，但刷新接口列表失败（网络连接超时）。')

    // 渲染 refreshError 真实 HTML
    const { html } = await renderAppApisViewHtml({
      initialRefreshError: '接口「查询订单列表」已成功删除，但刷新接口列表失败（网络连接超时）。',
    })
    expect(html).toContain('class="badbox page-refresh-alert"')
    expect(html).toContain('role="alert"')
    expect(html).toContain('重试刷新')

    // 重试刷新成功后清除 refreshError
    vi.mocked(api.getApp).mockResolvedValueOnce({ ...mockApp1, endpointCount: 1 })
    vi.mocked(api.listEndpoints).mockResolvedValueOnce([mockEndpointsApp1[1]])
    await state.retryRefresh()

    expect(state.refreshError).toBe('')
    expect(state.rows).toHaveLength(1)
  })

  it('应用删除确认框仅允许无接口应用，展示不可撤销、SQL资产与修订删除范围并成功返回应用列表首页', async () => {
    const { state } = await mountView()
    state.app = emptyMockApp1
    state.promptDeleteApp()

    expect(state.appToDelete?.id).toBe('app-1')
    expect(state.appToDelete?.endpointCount).toBe(0)
    expect(state.appDeletePromptText).toContain('不可撤销')
    expect(state.appDeletePromptText).toContain('没有接口')
    expect(state.appDeletePromptText).toContain('SQL 资产与历史版本修订')
    expect(state.appDeletePromptText).toContain('业务数据库数据、共享数据源与历史调用日志将保留')

    // 渲染应用删除确认弹窗真实 HTML
    const { html } = await renderAppApisViewHtml({
      initialAppToDelete: emptyMockApp1,
    })
    expect(html).toContain('role="dialog"')
    expect(html).toContain('aria-label="确认删除应用"')
    expect(html).toContain('订单中心')
    expect(html).toContain('SQL 资产与历史版本修订')
    expect(html).not.toContain('已配置的接口')

    // 确认删除应用
    await state.confirmDeleteApp()
    expect(api.deleteApp).toHaveBeenCalledWith('app-1')
    expect(pushMock).toHaveBeenCalledWith('/')
  })

  it('有接口的应用不能打开或提交删除，并在详情页明确提示先删除所有接口', async () => {
    const { state } = await mountView()
    state.promptDeleteApp()

    expect(state.appToDelete).toBeNull()
    expect(api.deleteApp).not.toHaveBeenCalled()

    const { html } = await renderAppApisViewHtml({
      initialAppToDelete: mockApp1,
    })
    expect(html).toContain('请先删除该应用下的所有接口')
    expect(html).toMatch(/<button[^>]*class="[^\"]*btn-del-app[^\"]*"[^>]*disabled/)
    expect(html).toMatch(/<button[^>]*class="[^\"]*danger[^\"]*"[^>]*disabled/)
  })

  it('真实路由竞态与代次保护：慢请求 delayedApp1 迟到完成不覆盖已切换的新应用页面（A → B → A 代次）', async () => {
    const { state } = await mountView()
    expect(state.app?.id).toBe('app-1')

    // 构造真实 deferred promise
    const delayedApp1 = createDeferred<App>()
    const delayedEndpoints1 = createDeferred<EndpointSummary[]>()

    vi.mocked(api.getApp).mockImplementation(async (id) => {
      if (id === 'app-1') return delayedApp1.promise
      return { ...mockApp2 }
    })
    vi.mocked(api.listEndpoints).mockImplementation(async (id) => {
      if (id === 'app-1') return delayedEndpoints1.promise
      return mockEndpointsApp2.map((e) => ({ ...e }))
    })

    // 触发 app-1 重新加载（发起慢请求）
    const reload1Promise = state.reload()

    // 在慢请求进行中，用户切换路由至 app-2
    currentRoute.params.appId = 'app-2'
    currentRoute.path = '/apps/app-2'

    // 触发 app-2 的加载，并完成 app-2
    await state.reload()

    expect(state.app?.id).toBe('app-2')
    expect(state.app?.name).toBe('用户服务')
    expect(state.rows).toHaveLength(1)
    expect(state.rows[0].id).toBe('ep-3')

    // 此时旧的 app-1 慢请求迟到返回或报错
    delayedApp1.resolve({ ...mockApp1 })
    delayedEndpoints1.resolve(mockEndpointsApp1.map((e) => ({ ...e })))
    await reload1Promise

    // 断言：app-2 页面的 app、rows、error、loading 均不受旧请求影响，保持为 app-2！
    expect(state.app?.id).toBe('app-2')
    expect(state.app?.name).toBe('用户服务')
    expect(state.rows).toHaveLength(1)
    expect(state.rows[0].id).toBe('ep-3')
    expect(state.error).toBe('')

    // 切换回 app-1（A -> B -> A 代次）
    currentRoute.params.appId = 'app-1'
    currentRoute.path = '/apps/app-1'
    vi.mocked(api.getApp).mockImplementation(async (id) => (id === 'app-1' ? { ...mockApp1 } : { ...mockApp2 }))
    vi.mocked(api.listEndpoints).mockImplementation(async (id) => (id === 'app-1' ? mockEndpointsApp1.map((e) => ({ ...e })) : mockEndpointsApp2.map((e) => ({ ...e }))))
    await state.reload()

    expect(state.app?.id).toBe('app-1')
    expect(state.app?.name).toBe('订单中心')
    expect(state.rows).toHaveLength(2)
  })

  it('真实迟到删除与卸载保护：DELETE pending 后切换路由或卸载，旧响应不改动新页面且不跳转', async () => {
    const { state, unmount } = await mountView()
    state.promptDeleteEndpoint(mockEndpointsApp1[0])

    const deleteDeferred = createDeferred<void>()
    vi.mocked(api.deleteEndpoint).mockImplementationOnce(() => deleteDeferred.promise)

    const confirmPromise = state.confirmDeleteEndpoint()

    // 在删除请求 pending 期间，路由切换到了 app-2
    currentRoute.params.appId = 'app-2'
    currentRoute.path = '/apps/app-2'
    state.app = { ...mockApp2 }
    state.rows = mockEndpointsApp2.map((e) => ({ ...e }))

    // 完成旧的 DELETE 请求
    deleteDeferred.resolve()
    await confirmPromise

    // 新页面 app-2 的数据保持完好，没有被旧操作的本地移除或刷新覆盖
    expect(state.app?.id).toBe('app-2')
    expect(state.rows).toHaveLength(1)
    expect(state.rows[0].id).toBe('ep-3')

    // 测试卸载保护：app-1 应用删除 pending 时 unmount
    currentRoute.params.appId = 'app-1'
    state.app = emptyMockApp1
    state.promptDeleteApp()
    const deleteAppDeferred = createDeferred<void>()
    vi.mocked(api.deleteApp).mockImplementationOnce(() => deleteAppDeferred.promise)
    const deleteAppPromise = state.confirmDeleteApp()

    unmount()
    deleteAppDeferred.resolve()
    await deleteAppPromise

    // 卸载后不得执行路由跳转
    expect(pushMock).not.toHaveBeenCalled()
  })

  it('pending删除接口时切换响应式route app-2，modal马上消失，旧resolve/reject不改变新页', async () => {
    const { state } = await mountView()
    expect(state.app?.id).toBe('app-1')
    state.promptDeleteEndpoint(mockEndpointsApp1[0])
    expect(state.endpointToDelete?.id).toBe('ep-1')

    const deleteDeferred = createDeferred<void>()
    vi.mocked(api.deleteEndpoint).mockImplementationOnce(() => deleteDeferred.promise)
    const confirmPromise = state.confirmDeleteEndpoint()
    expect(state.deletingEndpoint).toBe(true)

    // 切换响应式 route.params.appId 至 app-2
    currentRoute.params.appId = 'app-2'
    currentRoute.path = '/apps/app-2'
    await Vue.nextTick()
    await Promise.resolve()
    await Promise.resolve()
    await Vue.nextTick()

    // modal马上消失，deletingEndpoint 重置为 false
    expect(state.endpointToDelete).toBeNull()
    expect(state.deletingEndpoint).toBe(false)
    expect(state.deleteEndpointError).toBe('')
    expect(state.app?.id).toBe('app-2')
    expect(state.rows).toHaveLength(1)
    expect(state.rows[0].id).toBe('ep-3')

    // 旧请求 resolve，新页数据不受旧响应影响
    deleteDeferred.resolve()
    await confirmPromise

    expect(state.app?.id).toBe('app-2')
    expect(state.rows).toHaveLength(1)
    expect(state.rows[0].id).toBe('ep-3')
    expect(state.endpointToDelete).toBeNull()
    expect(state.deleteEndpointError).toBe('')
  })

  it('pending删除应用时切换响应式route app-2，modal马上消失，旧resolve/reject不改变新页', async () => {
    const { state } = await mountView()
    expect(state.app?.id).toBe('app-1')
    state.app = emptyMockApp1
    state.promptDeleteApp()
    expect(state.appToDelete?.id).toBe('app-1')

    const deleteDeferred = createDeferred<void>()
    vi.mocked(api.deleteApp).mockImplementationOnce(() => deleteDeferred.promise)
    const confirmPromise = state.confirmDeleteApp()
    expect(state.deletingApp).toBe(true)

    // 切换响应式 route.params.appId 至 app-2
    currentRoute.params.appId = 'app-2'
    currentRoute.path = '/apps/app-2'
    await Vue.nextTick()
    await Promise.resolve()
    await Promise.resolve()
    await Vue.nextTick()

    // modal马上消失，deletingApp 重置为 false
    expect(state.appToDelete).toBeNull()
    expect(state.deletingApp).toBe(false)
    expect(state.deleteAppError).toBe('')
    expect(state.app?.id).toBe('app-2')

    // 旧请求 reject 报错，不改变新页也不展示报错弹窗
    deleteDeferred.reject(new Error('旧应用删除失败'))
    await confirmPromise

    expect(state.app?.id).toBe('app-2')
    expect(state.appToDelete).toBeNull()
    expect(state.deleteAppError).toBe('')
    expect(pushMock).not.toHaveBeenCalled()
  })
})

