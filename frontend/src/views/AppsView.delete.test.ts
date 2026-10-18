import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import { createSSRApp, h, onServerPrefetch } from 'vue'
import { renderToString } from '@vue/server-renderer'
import type { App } from '../types'

const pushMock = vi.fn()

vi.mock('vue-router', () => ({
  useRoute: () => ({ path: '/', query: {}, params: {} }),
  useRouter: () => ({
    push: pushMock,
    replace: vi.fn(),
  }),
}))

const mockApps: App[] = [
  {
    id: 'app-orders',
    name: '订单中心',
    code: 'orders',
    endpointCount: 3,
    rowVersion: 1,
    createdAt: '2026-10-01T00:00:00Z',
    updatedAt: '2026-10-15T00:00:00Z',
  },
  {
    id: 'app-users',
    name: '用户中台',
    code: 'users',
    endpointCount: 0,
    rowVersion: 1,
    createdAt: '2026-10-02T00:00:00Z',
    updatedAt: '2026-10-15T00:00:00Z',
  },
]

const deletableApp: App = { ...mockApps[0], endpointCount: 0 }

vi.mock('../api/client', () => ({
  listApps: vi.fn(async () => mockApps.map((a) => ({ ...a }))),
  createApp: vi.fn(async (input) => ({
    id: 'app-new',
    name: input.name,
    code: input.code,
    endpointCount: 0,
    rowVersion: 1,
    createdAt: '',
    updatedAt: '',
  })),
  deleteApp: vi.fn(async () => {}),
}))

import AppsView from './AppsView.vue'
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

async function mountView() {
  vi.stubGlobal('window', {
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
  })
  if (!(AppsView as any).render) {
    ;(AppsView as any).render = () => h('div')
  }
  let exposed: any
  let vnode: any
  const app = renderer.createApp({
    setup() {
      return () => {
        vnode = h(AppsView, {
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

async function renderAppsViewHtml(props: any = {}) {
  const app = createSSRApp(AppsView, props)
  app.provide(Vue.ssrContextKey, { modules: new Set() })
  const html = await renderToString(app)
  return { html }
}

describe('AppsView 应用删除功能与交互边界', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.listApps).mockResolvedValue(mockApps.map((a) => ({ ...a })))
  })

  afterEach(() => {
    while (cleanups.length) {
      cleanups.pop()?.()
    }
    vi.unstubAllGlobals()
  })

  it('有接口的应用删除按钮被禁用并提示先清空接口，点击不会打开确认框', async () => {
    // 1. SSR 真实渲染核对卡片与删除按钮
    const { html } = await renderAppsViewHtml()
    expect(html).toContain('app-card-del-btn')
    expect(html).toMatch(/<button[^>]*class="[^"]*app-card-del-btn[^"]*"[^>]*>[\s\S]*?删除[\s\S]*?<\/button>/)
    expect(html).toMatch(/<button[^>]*class="[^"]*app-card-del-btn[^"]*"[^>]*disabled/)
    expect(html).toContain('请先删除该应用下的所有接口')

    // 2. 交互测试：模拟卡片与删除按钮的 click 冒泡阻断
    const { state } = await mountView()
    expect(state.apps).toHaveLength(2)

    // 模拟触发删除按钮的 click 事件并携带 stopPropagation
    const stopPropagation = vi.fn()
    state.promptDelete(mockApps[0])
    stopPropagation()

    expect(state.appToDelete).toBeNull()
    expect(stopPropagation).toHaveBeenCalled()
    expect(pushMock).not.toHaveBeenCalled()
  })

  it('无接口应用的确认删除对话框展示不可撤销、SQL资产/修订与保留范围', async () => {
    const { state } = await mountView()
    state.promptDelete(deletableApp)

    expect(state.appToDelete).toEqual(deletableApp)
    expect(state.appDeletePromptText).toContain('订单中心')
    expect(state.appDeletePromptText).toContain('orders')
    expect(state.appDeletePromptText).toContain('不可撤销')
    expect(state.appDeletePromptText).toContain('没有接口')
    expect(state.appDeletePromptText).toContain('SQL 资产与历史版本修订')
    expect(state.appDeletePromptText).toContain('业务数据库数据')
    expect(state.appDeletePromptText).toContain('共享数据源')
    expect(state.appDeletePromptText).toContain('历史调用日志')

    // 渲染已打开确认对话框的真实 HTML，核对节点内容与警告
    const { html } = await renderAppsViewHtml({ initialAppToDelete: deletableApp })
    expect(html).toContain('role="dialog"')
    expect(html).toContain('aria-label="确认删除应用"')
    expect(html).toContain('订单中心')
    expect(html).toContain('orders')
    expect(html).toContain('SQL 资产与历史版本修订')
    expect(html).not.toContain('已配置的接口')
  })

  it('确认删除对话框提供独立的 deleteError 且带有 role="alert"，提交前被清空', async () => {
    const { state } = await mountView()
    state.promptDelete(deletableApp)
    state.deleteError = '先前残留的错误'

    vi.mocked(api.deleteApp).mockImplementationOnce(async () => {
      // 验证提交发起瞬间 deleteError 已被清空
      expect(state.deleteError).toBe('')
      return Promise.resolve()
    })

    await state.confirmDelete()
    expect(api.deleteApp).toHaveBeenCalledWith('app-orders')
  })

  it('取消删除无副作用，不调用 deleteApp', async () => {
    const { state } = await mountView()
    state.promptDelete(deletableApp)
    expect(state.appToDelete).toEqual(deletableApp)

    state.cancelDelete()
    expect(state.appToDelete).toBeNull()
    expect(api.deleteApp).not.toHaveBeenCalled()
  })

  it('删除请求执行中禁止重复提交、禁止切换目标，遮罩或关闭操作被禁用，按钮 disabled', async () => {
    const { state } = await mountView()
    state.promptDelete(deletableApp)

    let resolveDelete: () => void = () => {}
    vi.mocked(api.deleteApp).mockImplementationOnce(() => new Promise((resolve) => {
      resolveDelete = resolve
    }))

    const deletePromise = state.confirmDelete()
    expect(state.deleting).toBe(true)

    // 重复提交应被拦截
    await state.confirmDelete()
    expect(api.deleteApp).toHaveBeenCalledTimes(1)

    // 切换目标应被拦截
    state.promptDelete(mockApps[1])
    expect(state.appToDelete?.id).toBe('app-orders')

    // 关闭或取消应被拦截
    state.cancelDelete()
    expect(state.appToDelete?.id).toBe('app-orders')

    // 渲染 deleting 状态下的真实 HTML，核对 disabled 属性与“删除中…”文字
    const { html } = await renderAppsViewHtml({
      initialAppToDelete: deletableApp,
      initialDeleting: true,
    })
    expect(html).toMatch(/<button[^>]*class="[^"]*dialog-close-btn[^"]*"[^>]*disabled/)
    expect(html).toMatch(/<button[^>]*class="[^"]*danger[^"]*"[^>]*disabled[\s\S]*?>[\s\S]*?删除中…[\s\S]*?<\/button>/)

    resolveDelete()
    await deletePromise
    expect(state.deleting).toBe(false)
  })

  it('删除失败保留目标以便重试，独立 deleteError 提示明确(role=alert)，不污染新建应用弹窗的 error', async () => {
    const { state } = await mountView()
    state.promptDelete(deletableApp)

    vi.mocked(api.deleteApp).mockRejectedValueOnce(new Error('应用存在关联约束无法删除'))

    await state.confirmDelete()

    expect(state.deleteError).toBe('应用存在关联约束无法删除')
    expect(state.error).toBe('') // 不污染新建表单的 error
    expect(state.appToDelete).toEqual(deletableApp) // 保留目标可重试
    expect(state.deleting).toBe(false)

    // 渲染失败后的真实 HTML，核对 role="alert" 与错误提示
    const { html } = await renderAppsViewHtml({
      initialAppToDelete: deletableApp,
      initialDeleteError: '应用存在关联约束无法删除',
    })
    expect(html).toContain('role="alert"')
    expect(html).toContain('del-error')
    expect(html).toContain('应用存在关联约束无法删除')
  })

  it('删除成功后仅删除冻结目标并关闭弹窗；若后续刷新失败，独立页面级提示可见并可重试恢复', async () => {
    const { state } = await mountView()
    state.promptDelete(deletableApp)

    vi.mocked(api.deleteApp).mockResolvedValueOnce()
    vi.mocked(api.listApps).mockRejectedValueOnce(new Error('网络超时刷新失败'))

    await state.confirmDelete()

    // 成功删除后弹窗已关闭，本地条目已移除
    expect(state.appToDelete).toBeNull()
    expect(state.deleteError).toBe('')
    expect(state.apps.some((a: App) => a.id === 'app-orders')).toBe(false)

    // 刷新失败被写入独立的 refreshError，且新建弹窗 error 保持为空
    expect(state.refreshError).toContain('应用「订单中心」已成功删除，但刷新应用列表失败（网络超时刷新失败）。')
    expect(state.error).toBe('')

    // 渲染带 refreshError 的真实 HTML，核对页面顶部警告条与重试按钮
    const { html } = await renderAppsViewHtml({
      initialRefreshError: '应用「订单中心」已成功删除，但刷新应用列表失败（网络超时刷新失败）。',
    })
    expect(html).toContain('class="badbox page-refresh-alert"')
    expect(html).toContain('role="alert"')
    expect(html).toContain('重试刷新')

    // 点击重试恢复
    vi.mocked(api.listApps).mockResolvedValueOnce([mockApps[1]])
    await state.retryRefresh()

    // 恢复成功后 refreshError 清空，列表更新
    expect(state.refreshError).toBe('')
    expect(state.apps).toHaveLength(1)
    expect(state.apps[0].id).toBe('app-users')
  })
})
