import { describe, expect, it, vi } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import type { App, Datasource, Endpoint } from '../types'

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

const mockApp: App = {
  id: 'app-1',
  name: '核心应用',
  code: 'core_app',
  endpointCount: 1,
  rowVersion: 2,
  createdAt: '2026-10-01T00:00:00Z',
  updatedAt: '2026-10-15T00:00:00Z',
}

const mockDatasources: Datasource[] = [{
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
}]

vi.mock('vue-router', () => ({
  RouterLink: { name: 'RouterLink', setup: (_props: any, { slots }: any) => () => slots.default?.() },
  useRoute: () => ({
    name: 'endpoint-edit',
    path: '/apps/app-1/endpoints/ep-1',
    fullPath: '/apps/app-1/endpoints/ep-1',
    params: { appId: 'app-1', endpointId: 'ep-1' },
    query: {},
  }),
  useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
  onBeforeRouteLeave: vi.fn(),
  onBeforeRouteUpdate: vi.fn(),
}))

vi.mock('../api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api/client')>()
  return {
    ...actual,
    getApp: vi.fn(async () => ({ ...mockApp })),
    listDatasources: vi.fn(async () => mockDatasources.map(datasource => ({ ...datasource }))),
    getEndpoint: vi.fn(async () => ({ ...publishedEndpoint })),
    deleteEndpoint: vi.fn(async () => {}),
    listRevisions: vi.fn(async () => []),
    analyzeSql: vi.fn(async () => ({ status: 'valid', statements: [] })),
  }
})

import EditorView from './EditorView.vue'

describe('EditorView 缓存操作入口收敛到独立缓存管理页', () => {
  it('已发布接口详情不再展示刷新缓存按钮', async () => {
    const app = createSSRApp(EditorView)
    const html = await renderToString(app)

    expect(html).not.toContain('刷新缓存')
    expect(html).not.toContain('refresh-cache')
  })
})
