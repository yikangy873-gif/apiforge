import { describe, expect, it, vi } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'

vi.mock('vue-router', () => ({
  useRoute: () => ({
    path: '/call-logs',
    query: { appId: 'app-test', endpointId: 'ep-test', outcome: 'success' },
  }),
  useRouter: () => ({
    push: vi.fn(),
    replace: vi.fn(),
  }),
}))

vi.mock('../api/client', () => ({
  listApps: vi.fn(async () => [
    { id: 'app-test', name: '测试应用', code: 'test_app', endpointCount: 1, createdAt: '', updatedAt: '' },
  ]),
  listEndpoints: vi.fn(async () => [
    { id: 'ep-test', appId: 'app-test', name: '测试接口', path: '/test/query', method: 'POST', datasourceId: null, datasourceName: '', testStatus: 'passed' },
  ]),
  listCallLogs: vi.fn(async () => ({
    items: [
      {
        id: 'log-001',
        time: '2026-10-14 12:00:00',
        appId: 'app-test',
        appCode: 'test_app',
        appName: '测试应用',
        endpointId: 'ep-test',
        endpointName: '测试接口',
        method: 'POST',
        path: '/api/open/test_app/test/query',
        revisionLabel: 'v2',
        revisionId: 'rev-uuid',
        outcome: 'success',
        result: '成功',
        code: '0000',
        httpStatus: 200,
        durationMs: 0,
        durationLabel: '0 ms',
        clientAddress: '127.0.0.1',
        failureReason: '',
        failed: false,
        params: { id: 10 },
      },
    ],
    total: 1,
    limit: 50,
    offset: 0,
  })),
}))

import CallLogsView from './CallLogsView.vue'

describe('CallLogsView 独立调用日志页面渲染', () => {
  it('正确渲染页面标题、筛选工具栏与表格列头', async () => {
    const app = createSSRApp(CallLogsView)
    const html = await renderToString(app)

    // 页面与审计中心标题
    expect(html).toContain('日志管理')
    expect(html).toContain('审计中心')
    expect(html).toContain('记录所有已发布接口的正式请求日志')

    // 筛选标签与选项
    expect(html).toContain('应用')
    expect(html).toContain('全部应用')
    expect(html).toContain('接口')
    expect(html).toContain('全部接口')
    expect(html).toContain('执行结果')
    expect(html).toContain('全部结果')
    expect(html).toContain('成功')
    expect(html).toContain('失败')
    expect(html).toContain('未知')
    expect(html).toContain('调用时间')
    expect(html).toContain('入参报文')
    expect(html).toContain('出参报文')
    expect(html).toContain('查询')
    expect(html).toContain('重置')

    // 空态与分页条
    expect(html).toContain('暂无调用记录')
    expect(html).toContain('上一页')
    expect(html).toContain('下一页')

    // 深链选中的应用与接口即使元数据未完成也拥有对应选中展示，避免筛选框空白
    expect(html).toContain('value="app-test"')
    expect(html).toContain('value="ep-test"')
  })

  it('正确渲染优化后的现代分页栏结构与可调整每页条数下拉选择框（10条、20条、50条）', async () => {
    const app = createSSRApp(CallLogsView)
    const html = await renderToString(app)

    expect(html).toContain('logs-pagination-bar')
    expect(html).toContain('total-badge')
    expect(html).toContain('page-size-selector')
    expect(html).toContain('page-size-select')
    expect(html).toContain('value="10"')
    expect(html).toContain('10 条 / 页')
    expect(html).toContain('value="20"')
    expect(html).toContain('20 条 / 页')
    expect(html).toContain('value="50"')
    expect(html).toContain('50 条 / 页')
    expect(html).toContain('pagination-nav-btn prev')
    expect(html).toContain('pagination-nav-btn next')
    expect(html).toContain('page-num-btn')
  })
})
