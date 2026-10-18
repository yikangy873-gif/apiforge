import { describe, expect, it, vi } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import type { App, EndpointSummary } from '../types'

vi.mock('vue-router', () => ({
  useRoute: () => ({ path: '/apps/app-1', params: { appId: 'app-1' }, query: {} }),
  useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
}))

const mockApp: App = {
  id: 'app-1',
  name: '订单中心',
  code: 'orders',
  endpointCount: 1,
  rowVersion: 1,
  createdAt: '2026-10-01T00:00:00Z',
  updatedAt: '2026-10-15T00:00:00Z',
}

const mockEndpoints: EndpointSummary[] = [{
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
}]

vi.mock('../api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api/client')>()
  return {
    ...actual,
    getApp: vi.fn(async () => ({ ...mockApp })),
    listEndpoints: vi.fn(async () => mockEndpoints.map(endpoint => ({ ...endpoint }))),
    deleteApp: vi.fn(async () => {}),
    deleteEndpoint: vi.fn(async () => {}),
  }
})

import AppApisView from './AppApisView.vue'

describe('AppApisView 缓存入口收敛到独立缓存管理页', () => {
  it('应用接口列表不再展示刷新全部缓存按钮', async () => {
    const app = createSSRApp(AppApisView, {
      initialApp: mockApp,
      initialRows: mockEndpoints,
      initialLoading: false,
    })
    app.provide('ssrContext', { modules: new Set() })
    const html = await renderToString(app)

    expect(html).not.toContain('刷新全部缓存')
    expect(html).not.toContain('btn-refresh-all-cache')
  })
})
