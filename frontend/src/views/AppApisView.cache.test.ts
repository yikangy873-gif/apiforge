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

const mockApp: App = {
  id: 'app-1',
  name: '订单中心',
  code: 'orders',
  endpointCount: 2,
  rowVersion: 1,
  createdAt: '2026-10-01T00:00:00Z',
  updatedAt: '2026-10-15T00:00:00Z',
}

const mockEndpoints: EndpointSummary[] = [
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

vi.mock('../api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api/client')>()
  return {
    ...actual,
    getApp: vi.fn(async () => ({ ...mockApp })),
    listEndpoints: vi.fn(async () => mockEndpoints.map((e) => ({ ...e }))),
    deleteApp: vi.fn(async () => {}),
    deleteEndpoint: vi.fn(async () => {}),
    refreshAllPublishedRouteCache: vi.fn(async () => ({
      cacheReady: true,
      written: 5,
      failed: 0,
      namespace: 'lingye:published-route:v1:test',
      message: '已完成全部接口缓存刷新',
    })),
  }
})

import AppApisView from './AppApisView.vue'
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

async function renderAppApisViewHtml(props = {}) {
  const app = createSSRApp(AppApisView, {
    initialApp: mockApp,
    initialRows: mockEndpoints,
    initialLoading: false,
    ...props,
  })
  app.provide(Vue.ssrContextKey, { modules: new Set() })
  const html = await renderToString(app)
  return { html }
}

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
  await Promise.resolve()
  await Vue.nextTick()
  const state = vnode?.component?.setupState || exposed
  return { state, unmount: () => app.unmount() }
}

describe('AppApisView 应用头部刷新全部缓存管理入口', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    currentRoute.params = { appId: 'app-1' }
    currentRoute.path = '/apps/app-1'
    vi.mocked(api.getApp).mockResolvedValue({ ...mockApp })
    vi.mocked(api.listEndpoints).mockResolvedValue(mockEndpoints.map((e) => ({ ...e })))
    vi.mocked(api.refreshAllPublishedRouteCache).mockResolvedValue({
      cacheReady: true,
      written: 5,
      failed: 0,
      namespace: 'lingye:published-route:v1:test',
      message: '已完成全部接口缓存刷新',
    })
  })

  afterEach(() => {
    while (cleanups.length) {
      cleanups.pop()?.()
    }
    vi.unstubAllGlobals()
  })

  it('应用头部渲染“刷新全部缓存”按钮', async () => {
    const { html } = await renderAppApisViewHtml()
    expect(html).toContain('btn-refresh-all-cache')
    expect(html).toContain('刷新全部缓存')
  })

  it('点击“刷新全部缓存”调用 refreshAllPublishedRouteCache 并展示写入及失败数量', async () => {
    const { state } = await mountView()
    expect(state.refreshAllCacheBusy).toBe(false)

    await state.refreshAllCache()

    expect(api.refreshAllPublishedRouteCache).toHaveBeenCalledTimes(1)
    expect(state.refreshAllCacheBusy).toBe(false)
    expect(state.allCacheWritten).toBe(5)
    expect(state.allCacheFailed).toBe(0)
    expect(state.allCacheSuccess).toContain('已完成全部接口缓存刷新')
  })

  it('全量刷新遇到失败或未就绪时展示错误提示与失败数量', async () => {
    vi.mocked(api.refreshAllPublishedRouteCache).mockResolvedValueOnce({
      cacheReady: false,
      written: 2,
      failed: 3,
      namespace: 'lingye:published-route:v1:partial',
      message: '全量缓存刷新未就绪，部分接口写入失败',
    })

    const { state } = await mountView()
    await state.refreshAllCache()

    expect(state.refreshAllCacheBusy).toBe(false)
    expect(state.allCacheWritten).toBe(2)
    expect(state.allCacheFailed).toBe(3)
    expect(state.allCacheError).toContain('全量缓存刷新未就绪')
  })

  it('后端抛出 503 或网络异常时展示明确错误信息', async () => {
    vi.mocked(api.refreshAllPublishedRouteCache).mockRejectedValueOnce(
      new ApiError('已发布接口缓存未启用', 503, { code: 'ROUTE_CACHE_UNAVAILABLE' })
    )

    const { state } = await mountView()
    await state.refreshAllCache()

    expect(state.refreshAllCacheBusy).toBe(false)
    expect(state.allCacheError).toContain('已发布接口缓存未启用')
  })

  it('正在刷新时防止重复触发', async () => {
    let resolvePromise: (value: any) => void
    const pendingPromise = new Promise((resolve) => {
      resolvePromise = resolve
    })
    vi.mocked(api.refreshAllPublishedRouteCache).mockReturnValueOnce(pendingPromise as any)

    const { state } = await mountView()
    const firstCall = state.refreshAllCache()
    expect(state.refreshAllCacheBusy).toBe(true)

    // 第二次触发应该被防抖/拦截
    await state.refreshAllCache()
    expect(api.refreshAllPublishedRouteCache).toHaveBeenCalledTimes(1)

    resolvePromise!({
      cacheReady: true,
      written: 1,
      failed: 0,
      message: '成功',
    })
    await firstCall
    expect(state.refreshAllCacheBusy).toBe(false)
  })
})
