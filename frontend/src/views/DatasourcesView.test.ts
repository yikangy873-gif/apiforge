import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest'
import * as Vue from 'vue'
import { createSSRApp, h } from 'vue'
import { renderToString } from '@vue/server-renderer'
import type { Datasource } from '../types'

const mockDatasources: Datasource[] = [
  {
    id: 'ds-1',
    name: '核心业务主库',
    dbType: 'postgresql',
    host: '10.0.0.12',
    port: 5432,
    database: 'core_business',
    schema: 'public',
    username: 'app_rw',
    options: 'sslmode=require',
    rowVersion: 3,
    status: 'connected',
    references: [
      { appId: 'app-crm', appName: 'CRM系统', endpointId: 'ep-1', endpointName: '获取客户画像', path: '/crm/customer/profile' },
      { appId: 'app-crm', appName: 'CRM系统', endpointId: 'ep-2', endpointName: '更新客户标签', path: '/crm/customer/tags' },
      { appId: 'app-order', appName: '订单中台', endpointId: 'ep-3', endpointName: '查询订单详情', path: '/order/detail' },
    ],
    createdAt: '2026-10-01T00:00:00Z',
    updatedAt: '2026-10-15T00:00:00Z',
  },
  {
    id: 'ds-2',
    name: '统计报表只读从库',
    dbType: 'postgresql',
    host: '10.0.0.99',
    port: 5433,
    database: 'analytics_db',
    schema: 'bi_report',
    username: 'ro_user',
    options: '',
    rowVersion: 2,
    status: 'stale',
    references: [
      { appId: 'app-bi', appName: 'BI看板', endpointId: 'ep-4', endpointName: '日活分析汇总', path: '/bi/dau/summary' },
    ],
    createdAt: '2026-10-05T00:00:00Z',
    updatedAt: '2026-10-15T01:00:00Z',
  },
  {
    id: 'ds-3',
    name: '新建待接入数据库',
    dbType: 'postgresql',
    host: '10.0.1.50',
    port: 5432,
    database: 'new_service_db',
    schema: 'public',
    username: 'db_admin',
    options: '',
    rowVersion: 1,
    status: 'untested',
    references: [],
    createdAt: '2026-10-15T02:00:00Z',
    updatedAt: '2026-10-15T02:00:00Z',
  },
]

vi.mock('../api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api/client')>()
  return {
    ...actual,
    listDatasources: vi.fn(async () => mockDatasources.map((d) => ({ ...d }))),
    testConnection: vi.fn(async () => ({
      unreachable: false,
      ok: true,
      proof: { token: 'backend' },
    })),
    createDatasource: vi.fn(async (body) => ({ id: 'ds-new', ...body, rowVersion: 1, status: 'untested', references: [] })),
    updateDatasource: vi.fn(async (id, body) => ({ id, ...body, rowVersion: (body.rowVersion ?? 1) + 1 })),
    invalidateDatasource: vi.fn(async (id) => ({
      ...(mockDatasources.find((d) => d.id === id) ?? mockDatasources[0]),
      id,
      status: 'stale',
      rowVersion: 9,
    })),
    listDatasourceReferences: vi.fn(async () => mockDatasources[0].references),
    deleteDatasource: vi.fn(async () => ({ deleted: true, references: [] })),
  }
})

import DatasourcesView from './DatasourcesView.vue'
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

function mountView() {
  vi.stubGlobal('window', {
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
  })
  if (!(DatasourcesView as any).render) {
    ;(DatasourcesView as any).render = () => h('div')
  }
  let exposed: any
  const app = renderer.createApp({
    setup() {
      return () => h(DatasourcesView, {
        ref: (el: any) => {
          exposed = el
        },
      })
    },
  })
  app.provide(Vue.ssrContextKey, { modules: new Set() })
  app.mount({})
  cleanups.push(() => app.unmount())
  return exposed
}

describe('DatasourcesView 数据源管理页整体布局与信息展示', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.listDatasources).mockResolvedValue(mockDatasources)
  })

  afterEach(() => {
    while (cleanups.length) {
      cleanups.pop()?.()
    }
    vi.unstubAllGlobals()
  })

  it('正确渲染页面标题、紧凑统计与口径说明', async () => {
    const app = createSSRApp(DatasourcesView)
    const html = await renderToString(app)

    // 页标题与副标题
    expect(html).toContain('数据源管理')
    expect(html).toContain('统一配置与管理 PostgreSQL 数据库连接')
    expect(html).toContain('状态反映最近保存时的连接验证结果')

    // 紧凑统计栏指标
    expect(html).toContain('数据源配置总数')
    expect(html).toContain('3') // rows.length
    expect(html).toContain('验证通过')
    expect(html).toContain('待重新验证')
    expect(html).toContain('尚未验证')
    expect(html).toContain('事务自动回滚保护')
    expect(html).toContain('保存时验证结果')

    // 筛选工具栏与搜索框
    expect(html).toContain('全部数据源')
    expect(html).toContain('搜索数据源名称、主机、库名...')
  })

  it('分行清晰标注主机端口与逻辑库/Schema，消除拥挤混淆', async () => {
    const app = createSSRApp(DatasourcesView)
    const html = await renderToString(app)

    // 分行网络连接信息：主机与端口
    expect(html).toContain('主机:')
    expect(html).toContain('10.0.0.12:5432')
    expect(html).toContain('10.0.0.99:5433')

    // 分行逻辑库信息：库名与模式
    expect(html).toContain('库名:')
    expect(html).toContain('core_business')
    expect(html).toContain('模式: public')
    expect(html).toContain('analytics_db')
    expect(html).toContain('模式: bi_report')
  })

  it('状态文案准确表达最近保存验证结果，杜绝虚假实时监控', async () => {
    const app = createSSRApp(DatasourcesView)
    const html = await renderToString(app)

    // 状态文案
    expect(html).toContain('最近保存验证通过')
    expect(html).toContain('配置已修改待重测')
    expect(html).toContain('尚未完成验证')
    expect(html).toContain('保存时验证结果')

    // 不包含容易误导为实时长连接/探活的文案
    expect(html).not.toContain('已连接正常')
    expect(html).not.toContain('实时探活')
  })

  it('关联接口展示总数徽标与可读应用/接口摘要', async () => {
    const app = createSSRApp(DatasourcesView)
    const html = await renderToString(app)

    // ds-1 有 3 个关联接口：展示数量与前 2 个，及 +1 更多
    expect(html).toContain('共 3 个接口引用')
    expect(html).toContain('CRM系统')
    expect(html).toContain('获取客户画像')
    expect(html).toContain('更新客户标签')
    expect(html).toContain('+1 更多')

    // ds-2 有 1 个关联接口
    expect(html).toContain('共 1 个接口引用')
    expect(html).toContain('BI看板')
    expect(html).toContain('日活分析汇总')

    // ds-3 无关联接口
    expect(html).toContain('暂无接口引用')
  })

  it('数据源名称与类型主次明确，提供突出的配置编辑入口', async () => {
    const app = createSSRApp(DatasourcesView)
    const html = await renderToString(app)

    // 主次层级：名称加粗突出，类型为 PostgreSQL 胶囊，辅以账号展示
    expect(html).toContain('核心业务主库')
    expect(html).toContain('PostgreSQL')
    expect(html).toContain('账号: app_rw')

    // 明确的配置编辑按钮
    expect(html).toContain('配置')
    expect(html).toContain('row-edit-btn')
  })

  it('空数据源状态呈现友好引导与新增入口', async () => {
    vi.mocked(api.listDatasources).mockResolvedValueOnce([])
    const app = createSSRApp(DatasourcesView)
    const html = await renderToString(app)

    expect(html).toContain('尚未添加任何数据库数据源')
    expect(html).toContain('配置并验证 PostgreSQL 数据源后')
    expect(html).toContain('立即新增数据源')
  })

  it('数据源加载失败时展示明确错误信息与重试按钮', async () => {
    vi.mocked(api.listDatasources).mockRejectedValueOnce(new Error('无法连接后端服务，请求超时'))
    const app = createSSRApp(DatasourcesView)
    const html = await renderToString(app)

    expect(html).toContain('数据源列表加载失败')
    expect(html).toContain('无法连接后端服务，请求超时')
    expect(html).toContain('重新加载')
  })

  it('支持名称、主机、库名搜索与状态过滤', async () => {
    const instance = mountView()
    await instance.reload()

    expect(instance.rows).toHaveLength(3)
    expect(instance.filteredRows).toHaveLength(3)

    // 按名称搜索
    instance.search = '报表'
    expect(instance.filteredRows).toHaveLength(1)
    expect(instance.filteredRows[0].name).toBe('统计报表只读从库')

    // 按主机地址搜索
    instance.search = '10.0.0.12'
    expect(instance.filteredRows).toHaveLength(1)
    expect(instance.filteredRows[0].name).toBe('核心业务主库')

    // 按库名搜索
    instance.search = 'new_service'
    expect(instance.filteredRows).toHaveLength(1)
    expect(instance.filteredRows[0].name).toBe('新建待接入数据库')

    // 清空搜索后按状态过滤
    instance.search = ''
    instance.filterStatus = 'connected'
    expect(instance.filteredRows).toHaveLength(1)
    expect(instance.filteredRows[0].name).toBe('核心业务主库')

    instance.filterStatus = 'stale'
    expect(instance.filteredRows).toHaveLength(1)
    expect(instance.filteredRows[0].name).toBe('统计报表只读从库')

    instance.filterStatus = 'untested'
    expect(instance.filteredRows).toHaveLength(1)
    expect(instance.filteredRows[0].name).toBe('新建待接入数据库')

    // 重置过滤
    instance.resetFilters()
    expect(instance.filterStatus).toBe('all')
    expect(instance.search).toBe('')
    expect(instance.filteredRows).toHaveLength(3)
  })

  it('编辑与新建弹窗业务语义完整，密码脱敏不回显，测试证明安全失效', async () => {
    const instance = mountView()
    await instance.reload()

    // 1. 新建弹窗重置表单，未输入密码时拦截保存
    instance.blank()
    expect(instance.open).toBe(true)
    expect(instance.editingId).toBeNull()
    expect(instance.form.port).toBe(5432)
    expect(instance.form.schema).toBe('public')

    instance.form.name = '测试新源'
    await instance.save()
    expect(instance.error).toContain('新建时要填写密码')

    // 2. 编辑已有数据源，密码不回显
    instance.edit(mockDatasources[0])
    expect(instance.open).toBe(true)
    expect(instance.editingId).toBe('ds-1')
    expect(instance.form.name).toBe('核心业务主库')
    expect(instance.form.host).toBe('10.0.0.12')
    expect(instance.password).toBe('') // 密码留空不回显

    // 3. 执行测试连接并获取证明
    await instance.test()
    expect(api.testConnection).toHaveBeenCalledTimes(1)
    expect(instance.testOk).toBe(true)
    expect(instance.testMessage).toContain('连接测试成功')

    // 4. 修改连接参数后，测试证明应自动失效并提示草稿变动
    instance.form.database = 'core_business_v2'
    instance.onConnectionInput()
    expect(instance.testOk).toBe(false)
    expect(instance.testMessage).toContain('正在编辑草稿，尚未保存')

    // 5. 保存并更新（原样携带读取时的 rowVersion）
    await instance.save()
    expect(api.updateDatasource).toHaveBeenCalledWith(
      'ds-1',
      expect.objectContaining({
        name: '核心业务主库',
        database: 'core_business_v2',
        rowVersion: 3,
      }),
      undefined // 证明已因修改参数而失效，不随变更发送旧证明
    )
    expect(instance.open).toBe(false)
  })

  it('编辑保存缺失 rowVersion 时阻止发送无保护请求并提示重新打开', async () => {
    const instance = mountView()
    await instance.reload()

    instance.edit({ ...mockDatasources[0], rowVersion: undefined as any })
    instance.form.name = '尝试无版本保存'
    await instance.save()

    expect(api.updateDatasource).not.toHaveBeenCalled()
    expect(instance.open).toBe(true)
    expect(instance.error).toContain('重新')
  })

  it('409 VERSION_CONFLICT 时保持弹窗、所有草稿输入与密码，不自动重试且明确提示复制后重新打开', async () => {
    const instance = mountView()
    await instance.reload()

    instance.edit(mockDatasources[0])
    instance.form.name = '核心业务主库-本地草稿'
    instance.form.host = '10.0.0.88'
    instance.form.port = 5434
    instance.form.database = 'core_business_draft'
    instance.form.username = 'draft_user'
    instance.form.options = 'application_name=lingye_draft'
    instance.password = 'MySecret#2026'
    instance.passwordDirty = true

    vi.mocked(api.updateDatasource).mockRejectedValueOnce(
      new api.ApiError('配置已被他人更新，请刷新后重试', 409, {
        code: 'VERSION_CONFLICT',
        rowVersion: 5,
      })
    )

    await instance.save()

    expect(api.updateDatasource).toHaveBeenCalledTimes(1)
    expect(api.updateDatasource).toHaveBeenCalledWith(
      'ds-1',
      expect.objectContaining({
        name: '核心业务主库-本地草稿',
        rowVersion: 3,
        password: 'MySecret#2026',
      }),
      undefined
    )
    expect(instance.open).toBe(true)
    expect(instance.form.name).toBe('核心业务主库-本地草稿')
    expect(instance.form.host).toBe('10.0.0.88')
    expect(instance.form.port).toBe(5434)
    expect(instance.form.database).toBe('core_business_draft')
    expect(instance.form.username).toBe('draft_user')
    expect(instance.form.options).toBe('application_name=lingye_draft')
    expect(instance.password).toBe('MySecret#2026')
    expect(instance.passwordDirty).toBe(true)
    expect(instance.error).toBe('配置已被他人更新，本地输入已保留，请先复制后重新打开最新配置')
  })

  it('删除数据源提供被引用接口预警与确认保护', async () => {
    const instance = mountView()
    await instance.reload()

    instance.edit(mockDatasources[0])
    await instance.askDelete()

    expect(api.listDatasourceReferences).toHaveBeenCalledWith('ds-1')
    expect(instance.confirmDelete).toBe(true)
    expect(instance.references).toHaveLength(3)

    // 引用数大于 0 时执行强行删除 (force: true)
    await instance.remove()
    expect(api.deleteDatasource).toHaveBeenCalledWith('ds-1', { force: true })
    expect(instance.confirmDelete).toBe(false)
    expect(instance.open).toBe(false)
  })

  it('保存 A 尚未返回期间关闭并切换编辑 B：A 迟到成功或 409 均不得关闭 B 弹窗、覆盖 B 版本或污染 B 错误，随后保存 B 仍发 B 原读取版本', async () => {
    const instance = mountView()
    await instance.reload()

    // 1. 打开 A (ds-1, rowVersion=3) 并发起慢速保存
    instance.edit(mockDatasources[0])
    instance.form.name = '核心业务主库-A修改'

    let resolveSaveA!: (value: Datasource) => void
    const deferredSaveA = new Promise<Datasource>((resolve) => {
      resolveSaveA = resolve
    })
    vi.mocked(api.updateDatasource).mockImplementationOnce(() => deferredSaveA)

    const saveAPromise = instance.save()
    expect(api.updateDatasource).toHaveBeenCalledTimes(1)
    expect(api.updateDatasource).toHaveBeenLastCalledWith(
      'ds-1',
      expect.objectContaining({ name: '核心业务主库-A修改', rowVersion: 3 }),
      undefined
    )

    // 2. A 尚未完成时关闭弹窗并打开编辑 B (ds-2, rowVersion=2)，填入 B 草稿与密码
    instance.open = false
    instance.edit(mockDatasources[1])
    instance.form.name = '统计报表只读从库-B草稿'
    instance.form.database = 'analytics_db_b_draft'
    instance.password = 'SecretB#2026'
    instance.passwordDirty = true

    // 3. A 迟到成功返回 (rowVersion=4)
    resolveSaveA({
      ...mockDatasources[0],
      name: '核心业务主库-A修改',
      rowVersion: 4,
    })
    await saveAPromise

    // B 必须仍保持打开，草稿、密码与原读取版本 2 不被污染
    expect(instance.open).toBe(true)
    expect(instance.editingId).toBe('ds-2')
    expect(instance.form.name).toBe('统计报表只读从库-B草稿')
    expect(instance.form.database).toBe('analytics_db_b_draft')
    expect(instance.password).toBe('SecretB#2026')
    expect(instance.passwordDirty).toBe(true)
    expect(instance.error).toBe('')

    // 4. 随后保存 B，必须仍然携带 B 原读取版本 2（绝不能带 A 的版本 4）
    await instance.save()
    expect(api.updateDatasource).toHaveBeenCalledTimes(2)
    expect(api.updateDatasource).toHaveBeenLastCalledWith(
      'ds-2',
      expect.objectContaining({
        name: '统计报表只读从库-B草稿',
        database: 'analytics_db_b_draft',
        password: 'SecretB#2026',
        rowVersion: 2,
      }),
      undefined
    )

    // 5. 验证迟到 409 同样不污染随后打开的 B 错误与草稿
    instance.edit(mockDatasources[0])
    instance.form.name = '核心业务主库-A再次修改'

    let rejectSaveA409!: (err: unknown) => void
    const deferredSaveA409 = new Promise<Datasource>((_resolve, reject) => {
      rejectSaveA409 = reject
    })
    vi.mocked(api.updateDatasource).mockImplementationOnce(() => deferredSaveA409)

    const saveA409Promise = instance.save()

    instance.open = false
    instance.edit(mockDatasources[1])
    instance.form.name = '统计报表只读从库-B第二次草稿'
    instance.password = 'SecretB2#2026'
    instance.passwordDirty = true

    rejectSaveA409(
      new api.ApiError('配置已被他人更新', 409, {
        code: 'VERSION_CONFLICT',
        rowVersion: 9,
      })
    )
    await saveA409Promise

    expect(instance.open).toBe(true)
    expect(instance.editingId).toBe('ds-2')
    expect(instance.form.name).toBe('统计报表只读从库-B第二次草稿')
    expect(instance.password).toBe('SecretB2#2026')
    expect(instance.error).toBe('')
  })
})
