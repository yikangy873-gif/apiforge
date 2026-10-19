import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import { createSSRApp, h } from 'vue'
import { renderToString } from '@vue/server-renderer'
import type { App, EndpointSummary } from '../types'

const apps: App[] = [
  {
    id: 'app-orders',
    name: '订单中心',
    code: 'orders',
    endpointCount: 2,
    rowVersion: 1,
    createdAt: '',
    updatedAt: '',
  },
  {
    id: 'app-users',
    name: '用户中心',
    code: 'users',
    endpointCount: 1,
    rowVersion: 1,
    createdAt: '',
    updatedAt: '',
  },
]

const endpoints: EndpointSummary[] = [
  {
    id: 'ep-order-list',
    appId: 'app-orders',
    name: '查询订单',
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
    id: 'ep-order-draft',
    appId: 'app-orders',
    name: '订单草稿',
    path: '/orders/draft',
    method: 'POST',
    datasourceId: 'ds-1',
    datasourceName: '主库',
    published: false,
    testStatus: 'untested',
    responseEncoding: 'structured',
    responseShape: 'object',
  },
  {
    id: 'ep-user-list',
    appId: 'app-users',
    name: '查询用户',
    path: '/users/list',
    method: 'GET',
    datasourceId: 'ds-1',
    datasourceName: '主库',
    published: true,
    testStatus: 'passed',
    responseEncoding: 'structured',
    responseShape: 'array',
  },
]

const status = {
  enabled: true,
  healthy: true,
  hits: 99,
  misses: 1,
  lastRebuildAt: '2026-10-18T12:00:00Z',
}

;(endpoints[0] as EndpointSummary & { cacheRefreshedAt?: string }).cacheRefreshedAt = '2026-10-19T12:05:00Z'
;(endpoints[2] as EndpointSummary & { cacheRefreshedAt?: string }).cacheRefreshedAt = '2026-10-19T12:03:00Z'
endpoints[0].publishedRevisionNumber = 11
endpoints[0].cacheRevisionNumber = 11
endpoints[2].publishedRevisionNumber = 4
endpoints[2].cacheRevisionNumber = 3

vi.mock('vue-router', () => ({
  useRoute: () => ({ path: '/cache-management', query: {} }),
  useRouter: () => ({ push: vi.fn() }),
}))

vi.mock('../api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api/client')>()
  return {
    ...actual,
    listApps: vi.fn(async () => apps.map(app => ({ ...app }))),
    listEndpoints: vi.fn(async (appId: string) => endpoints.filter(endpoint => endpoint.appId === appId).map(endpoint => ({ ...endpoint }))),
    getPublishedRouteCacheStatus: vi.fn(async () => ({ ...status })),
    refreshEndpointCache: vi.fn(async () => ({ cacheReady: true, written: 1, failed: 0, message: '接口缓存已刷新' })),
    refreshAllPublishedRouteCache: vi.fn(async () => ({ cacheReady: true, written: 2, failed: 0, message: '全部缓存已刷新' })),
  }
})

import CacheManagementView from './CacheManagementView.vue'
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
  if (!(CacheManagementView as any).render) {
    ;(CacheManagementView as any).render = () => h('div')
  }
  let vnode: any
  const app = renderer.createApp({
    setup() {
      return () => {
        vnode = h(CacheManagementView)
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
  return { state: vnode?.component?.setupState, unmount: () => app.unmount() }
}

describe('CacheManagementView 已发布接口缓存管理', () => {
  beforeEach(() => vi.clearAllMocks())

  afterEach(() => {
    while (cleanups.length) cleanups.pop()?.()
  })

  it('展示累计命中率和最近刷新，不展示近 24 小时口径', async () => {
    const app = createSSRApp(CacheManagementView)
    const html = await renderToString(app)

    expect(html).toContain('累计命中率')
    expect(html).toContain('最近刷新')
    expect(html).not.toContain('最近 24 小时')
    expect(html).not.toContain('最近24小时')
  })

  it('只加载已发布接口并支持应用与关键字筛选', async () => {
    const { state } = await mountView()

    expect(state.publishedRows).toHaveLength(2)
    expect(state.hitRate).toBe('99.0%')

    state.appFilter = 'app-orders'
    expect(state.filteredRows).toHaveLength(1)
    state.appFilter = 'all'
    state.search = '用户'
    expect(state.filteredRows).toHaveLength(1)
  })

  it('按接口自己的缓存刷新时间展示，并忽略全量刷新时间', async () => {
    const { state } = await mountView()

    const first = state.rows.find((row: EndpointSummary) => row.id === 'ep-order-list')
    const second = state.rows.find((row: EndpointSummary) => row.id === 'ep-user-list')
    expect(state.refreshTimeFor(first)).toBe('2026-10-19T12:05:00Z')
    expect(state.refreshTimeFor(second)).toBe('2026-10-19T12:03:00Z')
    expect(state.latestRefresh).toBe(state.formatRefreshTime('2026-10-19T12:05:00Z'))
    expect(state.latestRefresh).not.toBe(state.formatRefreshTime(status.lastRebuildAt))
  })

  it('展示发布版本和缓存快照版本', async () => {
    const { state } = await mountView()

    const current = state.rows.find((row: EndpointSummary) => row.id === 'ep-order-list')
    const stale = state.rows.find((row: EndpointSummary) => row.id === 'ep-user-list')
    expect(state.publishedVersionFor(current)).toBe('v11')
    expect(state.cachedVersionFor(current)).toBe('v11')
    expect(state.publishedVersionFor(stale)).toBe('v4')
    expect(state.cachedVersionFor(stale)).toBe('v3')
  })

  it('支持单接口和全量刷新', async () => {
    const { state } = await mountView()
    const row = state.publishedRows[0]

    await state.refreshRow(row)
    expect(api.refreshEndpointCache).toHaveBeenCalledWith('app-orders', 'ep-order-list')

    await state.refreshAll()
    expect(api.refreshAllPublishedRouteCache).toHaveBeenCalledTimes(1)
  })
})
