import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import { h } from 'vue'
import type { App, Datasource, Endpoint } from '../types'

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
    push: vi.fn(),
    replace: vi.fn(),
  }),
  onBeforeRouteLeave: vi.fn(),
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
    updateEndpoint: vi.fn(async (_appId, _id, body) => ({
      ...baseEndpoint,
      ...body,
      rowVersion: (body.rowVersion ?? 7) + 1,
    })),
    rollbackEndpoint: vi.fn(async (_appId, _id, body) => ({
      ...baseEndpoint,
      name: '恢复后的订单查询',
      sql: 'SELECT 2 AS ok',
      revisionId: 'rev-restored',
      rowVersion: (body.rowVersion ?? 7) + 1,
    })),
    listRevisions: vi.fn(async () => []),
    publishEndpoint: vi.fn(async () => ({
      ok: true,
      blocked: false,
      message: '发布成功',
      blockReasons: [],
      callUrl: 'POST http://127.0.0.1:18080/api/open/core_app/orders/query',
      revisionId: 'rev-current',
      publishedRevisionId: 'rev-current',
      publishedRevisionNumber: 3,
      publishedContract: {
        revisionId: 'rev-current',
        revisionNumber: 3,
        method: 'POST',
        path: '/orders/query',
        contentType: 'application/json',
        jsonExample: '{"orderId":1}',
        params: [],
      },
    })),
    testScript: vi.fn(async () => ({
      unreachable: false as const,
      committed: false,
      outcome: 'passed' as const,
      rolledBack: true,
      limitExceeded: null,
      statements: [],
      outputFields: ['ok'],
      revisionId: 'rev-current',
      revisionNumber: 3,
      testedRevisionNumber: 3,
      requestId: 'req-test-1',
    })),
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
  await Promise.resolve()
  const state = vnode?.component?.setupState || exposed
  return state
}

describe('EditorView 强制版本保护与 409 冲突草稿保留', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.getApp).mockResolvedValue({ ...mockApp })
    vi.mocked(api.listDatasources).mockResolvedValue(mockDatasources.map((d) => ({ ...d })))
    vi.mocked(api.getEndpoint).mockResolvedValue({ ...baseEndpoint })
  })

  afterEach(() => {
    while (cleanups.length) {
      cleanups.pop()?.()
    }
    vi.unstubAllGlobals()
  })

  it('保存接口时携带读取到的 rowVersion，409 冲突时保留本地草稿输入与测试入参且不自动重试', async () => {
    const vm = await mountEditor()
    expect(vm.endpoint.rowVersion).toBe(7)

    vm.form.name = '查询订单-本地草稿修改'
    vm.form.sql = 'SELECT 99 AS draft_val'
    vm.testBody = '{"orderId":999}'

    vi.mocked(api.updateEndpoint).mockRejectedValueOnce(
      new api.ApiError('配置已被他人更新，请刷新后重试', 409, {
        code: 'VERSION_CONFLICT',
        rowVersion: 8,
      })
    )

    await vm.save()

    expect(api.updateEndpoint).toHaveBeenCalledTimes(1)
    expect(api.updateEndpoint).toHaveBeenCalledWith(
      'app-1',
      'ep-1',
      expect.objectContaining({
        name: '查询订单-本地草稿修改',
        sql: 'SELECT 99 AS draft_val',
        rowVersion: 7,
      })
    )
    expect(vm.conflict).toBe(true)
    expect(vm.form.name).toBe('查询订单-本地草稿修改')
    expect(vm.form.sql).toBe('SELECT 99 AS draft_val')
    expect(vm.testBody).toBe('{"orderId":999}')
    expect(vm.errors.join(' ')).toContain('版本 8')
    expect(vm.errors.join(' ')).toContain('本地输入已保留')
  })

  it('保存已有接口时若缺失 rowVersion 则阻止发送无保护请求并提示重新加载', async () => {
    vi.mocked(api.getEndpoint).mockResolvedValueOnce({ ...baseEndpoint, rowVersion: undefined })
    const vm = await mountEditor()

    vm.form.name = '无版本草稿'
    const savePromise = vm.save()
    await Promise.resolve()
    await Promise.resolve()
    if (vm.confirmMessage) {
      vm.answerConfirm(false)
    }
    await savePromise

    expect(api.updateEndpoint).not.toHaveBeenCalled()
    expect(vm.errors.join(' ')).toContain('重新加载')
  })

  it('历史版本恢复携带当前 endpoint.rowVersion，缺失版本时阻止恢复并提示重新加载', async () => {
    vi.mocked(api.getEndpoint).mockResolvedValueOnce({ ...baseEndpoint, rowVersion: undefined })
    const vmMissing = await mountEditor()

    const missingPromise = vmMissing.rollback('rev-history-1')
    await Promise.resolve()
    if (vmMissing.confirmMessage) {
      vmMissing.answerConfirm(true)
    }
    await missingPromise
    expect(api.rollbackEndpoint).not.toHaveBeenCalled()
    expect(vmMissing.errors.join(' ')).toContain('重新加载')

    vi.mocked(api.getEndpoint)
      .mockResolvedValueOnce({ ...baseEndpoint })
      .mockResolvedValueOnce({
        ...baseEndpoint,
        name: '恢复后的订单查询',
        sql: 'SELECT 2 AS ok',
        revisionId: 'rev-restored',
        rowVersion: 8,
      })
    const vmValid = await mountEditor()
    const rollbackPromise = vmValid.rollback('rev-history-1')
    await Promise.resolve()
    if (vmValid.confirmMessage) {
      vmValid.answerConfirm(true)
    }
    await rollbackPromise

    expect(api.rollbackEndpoint).toHaveBeenCalledTimes(1)
    expect(api.rollbackEndpoint).toHaveBeenCalledWith('app-1', 'ep-1', {
      revisionId: 'rev-history-1',
      rowVersion: 7,
    })
    expect(vmValid.endpoint.rowVersion).toBe(8)
  })

  it('历史版本恢复遇到 409 冲突时保留当前草稿输入并明确提示冲突，不自动重试', async () => {
    const vm = await mountEditor()
    vm.form.name = '恢复前未保存草稿'
    vm.form.sql = 'SELECT 777 AS keep_me'
    vm.testBody = '{"draft":true}'

    vi.mocked(api.rollbackEndpoint).mockRejectedValueOnce(
      new api.ApiError('配置已被他人更新，请刷新后重试', 409, {
        code: 'VERSION_CONFLICT',
        rowVersion: 10,
      })
    )

    const rollbackPromise = vm.rollback('rev-history-1')
    await Promise.resolve()
    if (vm.confirmMessage) {
      vm.answerConfirm(true)
    }
    await rollbackPromise

    expect(api.rollbackEndpoint).toHaveBeenCalledTimes(1)
    expect(api.rollbackEndpoint).toHaveBeenCalledWith('app-1', 'ep-1', {
      revisionId: 'rev-history-1',
      rowVersion: 7,
    })
    expect(vm.conflict).toBe(true)
    expect(vm.form.name).toBe('恢复前未保存草稿')
    expect(vm.form.sql).toBe('SELECT 777 AS keep_me')
    expect(vm.testBody).toBe('{"draft":true}')
    expect(vm.errors.join(' ')).toContain('版本 10')
    expect(vm.errors.join(' ')).toContain('本地输入已保留')
  })

  it('P1: rollback 返回版本 8 (配置 A) 而随后 GET 返回陈旧版本 7 (配置 B) 或错误资源时，整体保留 A+8，严禁拼接出 B+8', async () => {
    const rolledConfigA: Endpoint = {
      ...baseEndpoint,
      id: 'ep-1',
      appId: 'app-1',
      name: '恢复配置A',
      path: '/orders/a',
      sql: 'SELECT /* A */ 100 AS order_a',
      params: [{ name: 'paramA', type: 'integer', required: true, sourceKey: 'paramA' }],
      responseEncoding: 'structured',
      responseScript: 'return [source: "A", rows: rows]',
      revisionId: 'rev-a-8',
      revisionNumber: 8,
      rowVersion: 8,
    }
    const staleConfigB: Endpoint = {
      ...baseEndpoint,
      id: 'ep-1',
      appId: 'app-1',
      name: '陈旧配置B',
      path: '/orders/b',
      sql: 'SELECT /* B */ 200 AS order_b',
      params: [{ name: 'paramB', type: 'string', required: false, sourceKey: 'paramB' }],
      responseEncoding: 'structured',
      responseScript: 'return [source: "B", rows: rows]',
      revisionId: 'rev-b-7',
      revisionNumber: 7,
      rowVersion: 7,
    }

    vi.mocked(api.getEndpoint)
      .mockResolvedValueOnce({ ...baseEndpoint })
      .mockResolvedValueOnce(staleConfigB)
    vi.mocked(api.rollbackEndpoint).mockResolvedValueOnce(rolledConfigA)

    const vm = await mountEditor()
    vm.testBody = '{"paramA":1}'

    const rollbackPromise = vm.rollback('rev-history-a')
    await Promise.resolve()
    if (vm.confirmMessage) {
      vm.answerConfirm(true)
    }
    await rollbackPromise

    expect(vm.endpoint.rowVersion).toBe(8)
    expect(vm.form.sql).toBe('SELECT /* A */ 100 AS order_a')
    expect(vm.form.path).toBe('/orders/a')
    expect(vm.form.responseScript).toBe('return [source: "A", rows: rows]')
    expect(vm.form.params.map((p: any) => p.name)).toEqual(['paramA'])

    const saveAfterRollback = vm.save()
    await Promise.resolve()
    await Promise.resolve()
    if (vm.confirmMessage) {
      vm.answerConfirm(false)
    }
    await saveAfterRollback
    expect(api.updateEndpoint).toHaveBeenCalledTimes(1)
    expect(api.updateEndpoint).toHaveBeenCalledWith(
      'app-1',
      'ep-1',
      expect.objectContaining({
        path: '/orders/a',
        sql: 'SELECT /* A */ 100 AS order_a',
        responseScript: 'return [source: "A", rows: rows]',
        rowVersion: 8,
      })
    )

    // 当后续 GET 返回错误资源或缺失版本的响应时，同样保持 rolledConfigA 安全不污染
    const wrongResourceEp: Endpoint = {
      ...baseEndpoint,
      id: 'ep-other',
      appId: 'app-other',
      path: '/wrong/path',
      sql: 'SELECT /* WRONG */ 999',
      responseScript: 'return [source: "WRONG"]',
      rowVersion: 99,
    }
    vi.mocked(api.rollbackEndpoint).mockResolvedValueOnce({
      ...rolledConfigA,
      rowVersion: 10,
      revisionId: 'rev-a-10',
    })
    vi.mocked(api.getEndpoint).mockResolvedValueOnce(wrongResourceEp)

    const rollbackWrongRes = vm.rollback('rev-history-a2')
    await Promise.resolve()
    if (vm.confirmMessage) {
      vm.answerConfirm(true)
    }
    await rollbackWrongRes

    expect(vm.endpoint.id).toBe('ep-1')
    expect(vm.endpoint.rowVersion).toBe(10)
    expect(vm.form.sql).toBe('SELECT /* A */ 100 AS order_a')
    expect(vm.form.path).toBe('/orders/a')

    // 当后续 GET 缺失 rowVersion 时，同样保留完整 rolled 结果
    vi.mocked(api.rollbackEndpoint).mockResolvedValueOnce({
      ...rolledConfigA,
      rowVersion: 11,
      revisionId: 'rev-a-11',
    })
    vi.mocked(api.getEndpoint).mockResolvedValueOnce({
      ...staleConfigB,
      rowVersion: undefined,
    })
    const rollbackMissingVerFresh = vm.rollback('rev-history-a3')
    await Promise.resolve()
    if (vm.confirmMessage) {
      vm.answerConfirm(true)
    }
    await rollbackMissingVerFresh
    expect(vm.endpoint.rowVersion).toBe(11)
    expect(vm.form.sql).toBe('SELECT /* A */ 100 AS order_a')
    expect(vm.form.path).toBe('/orders/a')

    // 当同资源且 GET 确实更新（版本 13 > rolled 12）时，整份采用最新配置 C+13
    const newerConfigC: Endpoint = {
      ...baseEndpoint,
      id: 'ep-1',
      appId: 'app-1',
      name: '同资源更新配置C',
      path: '/orders/c',
      sql: 'SELECT /* C */ 300 AS order_c',
      params: [{ name: 'paramA', type: 'integer', required: true, sourceKey: 'paramA' }],
      responseEncoding: 'structured',
      responseScript: 'return [source: "C", rows: rows]',
      revisionId: 'rev-c-13',
      revisionNumber: 13,
      rowVersion: 13,
    }
    vi.mocked(api.rollbackEndpoint).mockResolvedValueOnce({
      ...rolledConfigA,
      rowVersion: 12,
      revisionId: 'rev-a-12',
    })
    vi.mocked(api.getEndpoint).mockResolvedValueOnce(newerConfigC)
    const rollbackNewerFresh = vm.rollback('rev-history-a4')
    await Promise.resolve()
    if (vm.confirmMessage) {
      vm.answerConfirm(true)
    }
    await rollbackNewerFresh
    expect(vm.endpoint.rowVersion).toBe(13)
    expect(vm.form.sql).toBe('SELECT /* C */ 300 AS order_c')
    expect(vm.form.path).toBe('/orders/c')
    expect(vm.form.responseScript).toBe('return [source: "C", rows: rows]')

    // 当 rollbackEndpoint 自身返回错资源或无版本时，拒绝污染当前接口
    vi.mocked(api.rollbackEndpoint).mockResolvedValueOnce(wrongResourceEp)
    const rollbackInvalidRolled = vm.rollback('rev-history-a5')
    await Promise.resolve()
    if (vm.confirmMessage) {
      vm.answerConfirm(true)
    }
    await rollbackInvalidRolled
    expect(vm.endpoint.id).toBe('ep-1')
    expect(vm.endpoint.rowVersion).toBe(13)
    expect(vm.form.sql).toBe('SELECT /* C */ 300 AS order_c')
  })

  it('P2: rollback 在确认弹窗未结束期间若切换资源或 endpoint 版本已变，取消恢复且不向新资源或新版本发送旧恢复请求', async () => {
    const vm = await mountEditor()
    expect(vm.endpoint.id).toBe('ep-1')
    expect(vm.endpoint.rowVersion).toBe(7)

    // 场景 1：确认未结束时当前接口版本发生变化（不能偷取新版本 9 发送）
    const pVersionChanged = vm.rollback('rev-old-ep1')
    await Promise.resolve()
    expect(Boolean(vm.confirmMessage)).toBe(true)

    vm.endpoint = {
      ...vm.endpoint,
      rowVersion: 9,
      sql: 'SELECT 9 AS updated_during_confirm',
    }
    vm.answerConfirm(true)
    await pVersionChanged

    expect(api.rollbackEndpoint).not.toHaveBeenCalled()
    expect(vm.endpoint.rowVersion).toBe(9)

    // 场景 2：确认未结束时切换到另一接口 ep-2（不能向 ep-2 发送 ep-1 的历史 revisionId）
    const pResourceSwitched = vm.rollback('rev-only-for-ep1')
    await Promise.resolve()
    expect(Boolean(vm.confirmMessage)).toBe(true)

    vm.app = { ...mockApp, id: 'app-2', name: '第二应用' }
    vm.endpoint = {
      ...baseEndpoint,
      id: 'ep-2',
      appId: 'app-2',
      name: '另一接口',
      path: '/ep2',
      sql: 'SELECT 222 AS ep2_sql',
      revisionId: 'rev-ep2-cur',
      rowVersion: 3,
    }
    vm.answerConfirm(true)
    await pResourceSwitched

    expect(api.rollbackEndpoint).not.toHaveBeenCalled()
    expect(vm.endpoint.id).toBe('ep-2')
    expect(vm.endpoint.rowVersion).toBe(3)
  })

  it('同 revisionId 下服务端 rowVersion 7→8 且 name/testInput 变化时，refreshOnlineState 与发布后 GET 均保留本地草稿、不抬高旧草稿版本并阻止随后的无确认 PUT 保存', async () => {
    const initialA: Endpoint = {
      ...baseEndpoint,
      name: '本地名称A',
      revisionId: 'rev-current',
      testedRevisionId: 'rev-current',
      testCurrent: true,
      rowVersion: 7,
      testInput: { payload: { orderId: 1 }, headers: {}, query: {} },
    }
    const serverSameRevB: Endpoint = {
      ...baseEndpoint,
      name: '他人更新名称B',
      revisionId: 'rev-current',
      testedRevisionId: 'rev-current',
      testCurrent: true,
      rowVersion: 8,
      testInput: { payload: { orderId: 999 }, headers: {}, query: {} },
      published: true,
      publishedRevisionId: 'rev-current',
      publishedRevisionNumber: 3,
      publishedContract: {
        revisionId: 'rev-current',
        revisionNumber: 3,
        method: 'POST',
        path: '/orders/query',
        contentType: 'application/json',
        jsonExample: '{"orderId":1}',
        params: [],
      },
    }

    // 路径 1：refreshOnlineState
    vi.mocked(api.getEndpoint)
      .mockResolvedValueOnce(initialA)
      .mockResolvedValueOnce(serverSameRevB)

    const vm1 = await mountEditor()
    expect(vm1.form.name).toBe('本地名称A')
    expect(JSON.parse(vm1.testBody)).toEqual({ orderId: 1 })
    expect(vm1.endpoint.rowVersion).toBe(7)

    await vm1.refreshOnlineState()

    expect(vm1.conflict).toBe(true)
    expect(vm1.form.name).toBe('本地名称A')
    expect(JSON.parse(vm1.testBody)).toEqual({ orderId: 1 })
    expect(vm1.endpoint.rowVersion).toBe(7)

    await vm1.save()
    expect(api.updateEndpoint).not.toHaveBeenCalled()

    // 路径 2：publish 后 GET
    vi.mocked(api.getEndpoint)
      .mockResolvedValueOnce(initialA)
      .mockResolvedValueOnce(serverSameRevB)

    const vm2 = await mountEditor()
    expect(vm2.form.name).toBe('本地名称A')
    expect(JSON.parse(vm2.testBody)).toEqual({ orderId: 1 })
    expect(vm2.endpoint.rowVersion).toBe(7)

    await vm2.publish()

    expect(vm2.conflict).toBe(true)
    expect(vm2.form.name).toBe('本地名称A')
    expect(JSON.parse(vm2.testBody)).toEqual({ orderId: 1 })
    expect(vm2.endpoint.rowVersion).toBe(7)

    await vm2.save()
    expect(api.updateEndpoint).not.toHaveBeenCalled()
  })

  it('测试完成后状态刷新 GET：同 revisionId 下服务端 rowVersion 7→8 且 name/testInput 变化时，保留原草稿与原 token 7、置 conflict=true 并阻止随后的 save 或 saveAndRun 发送 PUT', async () => {
    const initialA: Endpoint = {
      ...baseEndpoint,
      name: '本地名称A',
      revisionId: 'rev-current',
      testedRevisionId: 'rev-current',
      testCurrent: true,
      rowVersion: 7,
      testInput: { payload: { orderId: 1 }, headers: {}, query: {} },
    }
    const serverSameRevB: Endpoint = {
      ...baseEndpoint,
      name: '他人更新名称B',
      revisionId: 'rev-current',
      testedRevisionId: 'rev-current',
      testCurrent: true,
      rowVersion: 8,
      testInput: { payload: { orderId: 999 }, headers: {}, query: {} },
    }

    vi.mocked(api.getEndpoint)
      .mockResolvedValueOnce(initialA)
      .mockResolvedValueOnce(serverSameRevB)

    const vm = await mountEditor()
    expect(vm.form.name).toBe('本地名称A')
    expect(JSON.parse(vm.testBody)).toEqual({ orderId: 1 })
    expect(vm.endpoint.rowVersion).toBe(7)

    await vm.runTest()

    expect(api.testScript).toHaveBeenCalledTimes(1)
    expect(vm.result).toBeTruthy()
    expect(vm.result.unreachable).toBe(false)
    expect(vm.conflict).toBe(true)
    expect(vm.errorModalOpen).toBe(true)
    expect(vm.form.name).toBe('本地名称A')
    expect(JSON.parse(vm.testBody)).toEqual({ orderId: 1 })
    expect(vm.endpoint.name).toBe('本地名称A')
    expect(vm.endpoint.rowVersion).toBe(7)

    await vm.save()
    await vm.saveAndRun()
    expect(api.updateEndpoint).not.toHaveBeenCalled()
  })
})
