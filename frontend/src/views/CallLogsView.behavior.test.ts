import { afterEach, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import * as stateHelpers from '../callLogsState'
import { normalizeCallLogsResult, formatAuditTime, copyText } from '../open/call'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from '@vue/compiler-sfc'
import { transformSync } from 'esbuild'

const descriptor = parse(readFileSync(new URL('./CallLogsView.vue', import.meta.url), 'utf8')).descriptor
const script = compileScript(descriptor, { id: 'log-persistence-behavior', genDefaultAs: 'component' })
const code = transformSync(script.content, { loader: 'ts', format: 'esm' }).code.replace(/^import[\s\S]*?from ["'][^"']+["'];?\n/gm, '')
const factory = new Function('context', `const { defineComponent, computed, ref, watch, onMounted, onBeforeUnmount, useRoute, useRouter, api, formatAuditTime, copyText, parseCallLogsQuery, serializeCallLogsQuery, createRequestSequenceGuard, computePagination, normalizePageBound, deriveAppOptions, deriveEndpointOptions, callLogPersistenceWarning, PAGE_SIZE, COUNT_CAP } = context; const _defineComponent=defineComponent; const ScrollText={},RefreshCw={},ChevronLeft={},ChevronRight={},AlertCircle={},AlertTriangle={},Check={},Copy={},X={},Loader2={},Search={},RotateCcw={},BarChart3={},UiSelect={}; ${code}; return component`)
const renderer = Vue.createRenderer<any, any>({ createElement: () => ({}), createText: () => ({}), createComment: () => ({}), insert: () => {}, remove: () => {}, setText: () => {}, setElementText: () => {}, patchProp: () => {}, parentNode: () => null, nextSibling: () => null })
const persistence = (patch: Record<string, unknown> = {}) => ({ durable: false, failureCount: 1, pendingCount: 2, pendingLimit: 100, droppedCount: 0, lastFailureAt: '2026-10-15T04:00:00Z', lastFailureCode: 'LOG_PERSIST_FAILED', ...patch })
const tick = async () => { await Promise.resolve(); await Vue.nextTick(); await Promise.resolve(); await Vue.nextTick() }
let unmount: (() => void) | undefined
afterEach(() => { unmount?.(); unmount = undefined; vi.unstubAllGlobals() })

function mount(status: Record<string, unknown>, overrides: Record<string, unknown> = {}) {
  vi.stubGlobal('window', { addEventListener: vi.fn(), removeEventListener: vi.fn() })
  const api = { listApps: vi.fn(async () => []), listEndpoints: vi.fn(async () => []), listCallLogs: vi.fn(async () => normalizeCallLogsResult({ items: [{ id: 'log', outcome: 'success', requestId: 'req-one', durable: false }], total: 1, persistence: status })), ...overrides } as any
  const component = factory({ ...Vue, ...stateHelpers, api, formatAuditTime, copyText, useRoute: () => ({ path: '/call-logs', query: {} }), useRouter: () => ({ push: () => Promise.resolve(), replace: () => Promise.resolve() }) })
  let state: any
  const app = renderer.createApp({ setup: () => { state = component.setup({}, { expose: () => {}, emit: () => {} }); return () => Vue.h('div') } })
  app.mount({}); unmount = () => app.unmount()
  return { api, state }
}

it('shows pending persistence without changing the business result and clears the warning after refresh recovery', async () => {
  const { state, api } = mount(persistence()); await tick()
  expect(state.persistenceWarning?.value).toContain('2 条等待保存')
  expect(state.persistenceWarning.value).toContain('当前列表可能不完整')
  expect(state.items.value[0].outcome).toBe('success')
  expect(state.items.value[0].requestId).toBe('req-one')
  api.listCallLogs.mockResolvedValueOnce(normalizeCallLogsResult({ items: [], persistence: persistence({ durable: true, pendingCount: 0 }) }))
  await state.fetchLogs()
  expect(state.persistenceWarning.value).toBe('')
  expect(api.listCallLogs).toHaveBeenCalledTimes(2)
})

it('keeps a missing-record warning when pending records recover but some records were dropped', async () => {
  const { state } = mount(persistence({ durable: true, pendingCount: 0, droppedCount: 3 })); await tick()
  expect(state.persistenceWarning?.value).toContain('3 条未保留')
  expect(state.persistenceWarning.value).toContain('请勿因日志缺失重复提交')
})

it('resolvedResponseBody preserves real null, false, 0, empty string and does not fake error or history message when missing', async () => {
  const { state } = mount(persistence({ durable: true, pendingCount: 0 })); await tick()

  // 1. null response body preserved
  const nullLog = { id: 'l1', failed: false, responseBody: null } as any
  expect(state.resolvedResponseBody(nullLog)).toBeNull()
  expect(state.formatResponseBodyText ? state.formatResponseBodyText(state.resolvedResponseBody(nullLog)) : state.formatJson(state.resolvedResponseBody(nullLog))).toBe('null')

  // 2. false response body preserved
  const falseLog = { id: 'l2', failed: false, responseBody: false } as any
  expect(state.resolvedResponseBody(falseLog)).toBe(false)
  expect(state.formatResponseBodyText ? state.formatResponseBodyText(state.resolvedResponseBody(falseLog)) : state.formatJson(state.resolvedResponseBody(falseLog))).toBe('false')

  // 3. 0 response body preserved
  const zeroLog = { id: 'l3', failed: false, responseBody: 0 } as any
  expect(state.resolvedResponseBody(zeroLog)).toBe(0)
  expect(state.formatResponseBodyText ? state.formatResponseBodyText(state.resolvedResponseBody(zeroLog)) : state.formatJson(state.resolvedResponseBody(zeroLog))).toBe('0')

  // 4. empty string response body preserved
  const emptyStrLog = { id: 'l4', failed: false, responseBody: '' } as any
  expect(state.resolvedResponseBody(emptyStrLog)).toBe('')

  // 5. Missing responseBody on failed call - MUST NOT fake error JSON or infer history
  const failedMissingLog = {
    id: 'l5',
    failed: true,
    code: '500',
    httpStatus: 500,
    failureReason: 'DB connection error',
    responseBody: undefined,
  } as any
  const failedResolved = state.resolvedResponseBody(failedMissingLog)
  expect(failedResolved).toBeUndefined()
  const failedFormatted = state.formatResponseBodyText ? state.formatResponseBodyText(failedResolved) : state.formatJson(failedResolved)
  expect(failedFormatted).toBe('该调用未采集返回报文')
  expect(failedFormatted).not.toContain('DB connection error')
  expect(failedFormatted).not.toContain('历史调用快照')

  // 6. Missing responseBody on success call - MUST NOT fake history message
  const successMissingLog = {
    id: 'l6',
    failed: false,
    responseBody: undefined,
  } as any
  const successResolved = state.resolvedResponseBody(successMissingLog)
  expect(successResolved).toBeUndefined()
  const successFormatted = state.formatResponseBodyText ? state.formatResponseBodyText(successResolved) : state.formatJson(successResolved)
  expect(successFormatted).toBe('该调用未采集返回报文')
  expect(successFormatted).not.toContain('历史调用快照')
})

it('isStructuredAvailable only allows non-empty arrays where every item is a non-null, non-array object with properties', async () => {
  const { state } = mount(persistence({ durable: true, pendingCount: 0 })); await tick()

  // Plain/primitive arrays must be disabled (JSON code view only)
  expect(state.isStructuredAvailable([1, 2])).toBe(false)
  expect(state.isStructuredAvailable(['a', 'b'])).toBe(false)
  expect(state.isStructuredAvailable([true, false])).toBe(false)

  // Mixed arrays must be disabled (avoid blank or row[col] crash)
  expect(state.isStructuredAvailable([{ id: 1 }, null])).toBe(false)
  expect(state.isStructuredAvailable([null, { id: 1 }])).toBe(false)
  expect(state.isStructuredAvailable([{ id: 1 }, 'string'])).toBe(false)
  expect(state.isStructuredAvailable([{ id: 1 }, 123])).toBe(false)

  // Nested arrays must be disabled
  expect(state.isStructuredAvailable([[1, 2], [3, 4]])).toBe(false)
  expect(state.isStructuredAvailable([{ id: 1 }, [2, 3]])).toBe(false)

  // Empty array and empty objects must be disabled
  expect(state.isStructuredAvailable([])).toBe(false)
  expect(state.isStructuredAvailable([{}])).toBe(false)
  expect(state.isStructuredAvailable({})).toBe(false)

  // Primitives, null, undefined must be disabled
  expect(state.isStructuredAvailable(null)).toBe(false)
  expect(state.isStructuredAvailable(undefined)).toBe(false)
  expect(state.isStructuredAvailable('')).toBe(false)
  expect(state.isStructuredAvailable(0)).toBe(false)
  expect(state.isStructuredAvailable(false)).toBe(false)

  // Valid non-empty array of objects with keys allows structured table
  expect(state.isStructuredAvailable([{ id: 1 }, { id: 2, name: 'item' }])).toBe(true)

  // Valid non-empty plain object allows structured object view
  expect(state.isStructuredAvailable({ id: 1, name: 'item' })).toBe(true)
})

it('extractStructuredData classifies non-uniform or non-object arrays as list and uniform object arrays as table', async () => {
  const { state } = mount(persistence({ durable: true, pendingCount: 0 })); await tick()

  // Plain array -> list (not table, avoiding column generation or table rendering)
  expect(state.extractStructuredData([1, 2])).toEqual({ type: 'list', items: [1, 2] })

  // Nested array -> list (must NOT be treated as table with numeric columns)
  expect(state.extractStructuredData([[1, 2]])).toEqual({ type: 'list', items: [[1, 2]] })

  // Mixed array -> list (must NOT enter table where row[col] could hit null/primitive)
  expect(state.extractStructuredData([{ id: 1 }, null])).toEqual({ type: 'list', items: [{ id: 1 }, null] })

  // Valid uniform object array -> table with extracted columns and rows
  const tableData = state.extractStructuredData([{ id: 1, name: 'first' }, { id: 2, age: 20 }])
  expect(tableData.type).toBe('table')
  expect(tableData.columns).toEqual(['id', 'name', 'age'])
  expect(tableData.rows).toHaveLength(2)
})

it('formatTableCell safely handles null rows and preserves real null, false, 0, empty string vs missing field', async () => {
  const { state } = mount(persistence({ durable: true, pendingCount: 0 })); await tick()

  // Null or non-object row must safely return placeholder without throwing TypeError
  expect(state.formatTableCell(null, 'id')).toBe('—')
  expect(state.formatTableCell(undefined, 'id')).toBe('—')
  expect(state.formatTableCell('not an object', 'id')).toBe('—')

  const testRow = {
    validZero: 0,
    validFalse: false,
    validEmptyStr: '',
    validNull: null,
    validStr: 'hello',
    validNestedObj: { sub: 1 },
  }

  // 1. Missing field in row -> '—'
  expect(state.formatTableCell(testRow, 'missingCol')).toBe('—')

  // 2. Real null -> 'null'
  expect(state.formatTableCell(testRow, 'validNull')).toBe('null')

  // 3. Real false -> 'false'
  expect(state.formatTableCell(testRow, 'validFalse')).toBe('false')

  // 4. Real 0 -> '0'
  expect(state.formatTableCell(testRow, 'validZero')).toBe('0')

  // 5. Empty string -> ''
  expect(state.formatTableCell(testRow, 'validEmptyStr')).toBe('')

  // 6. Regular string -> 'hello'
  expect(state.formatTableCell(testRow, 'validStr')).toBe('hello')

  // 7. Nested object -> serialized JSON
  expect(state.formatTableCell(testRow, 'validNestedObj')).toBe('{"sub":1}')
})

it('openDetail integrates structured availability correctly for request and response data', async () => {
  const { state } = mount(persistence({ durable: true, pendingCount: 0 })); await tick()

  // Case A: primitive params and mixed responseBody -> structure unavailable for both
  const logA = {
    id: 'log-a',
    params: [1, 2],
    responseBody: [{ id: 1 }, null],
  } as any
  state.openDetail(logA)
  expect(state.detailLog.value).toEqual(logA)
  expect(state.requestViewMode.value).toBe('code')
  expect(state.responseViewMode.value).toBe('code')
  expect(state.isStructuredAvailable(state.detailLog.value.params)).toBe(false)
  expect(state.isStructuredAvailable(state.resolvedResponseBody(state.detailLog.value))).toBe(false)

  // Case B: plain object params and uniform object array responseBody -> structure available for both
  const logB = {
    id: 'log-b',
    params: { page: 1, keyword: 'lingye' },
    responseBody: [
      { id: 101, name: 'alpha', active: false, count: 0, tag: '', note: null },
      { id: 102, name: 'beta' },
    ],
  } as any
  state.openDetail(logB)
  expect(state.detailLog.value).toEqual(logB)
  expect(state.isStructuredAvailable(state.detailLog.value.params)).toBe(true)
  expect(state.isStructuredAvailable(state.resolvedResponseBody(state.detailLog.value))).toBe(true)

  // Params structured as object
  expect(state.requestStructured.value.type).toBe('object')
  expect(state.requestStructured.value.entries).toHaveLength(2)

  // Response structured as table
  expect(state.responseStructured.value.type).toBe('table')
  expect(state.responseStructured.value.columns).toEqual(['id', 'name', 'active', 'count', 'tag', 'note'])
  expect(state.responseStructured.value.rows).toHaveLength(2)

  // Table cell values check
  const row0 = state.responseStructured.value.rows[0]
  expect(state.formatTableCell(row0, 'active')).toBe('false')
  expect(state.formatTableCell(row0, 'count')).toBe('0')
  expect(state.formatTableCell(row0, 'tag')).toBe('')
  expect(state.formatTableCell(row0, 'note')).toBe('null')

  const row1 = state.responseStructured.value.rows[1]
  expect(state.formatTableCell(row1, 'active')).toBe('—')
  expect(state.formatTableCell(row1, 'count')).toBe('—')
  expect(state.formatTableCell(row1, 'name')).toBe('beta')
})

it('onSearch and onResetFilters forward time range and fuzzy keywords to listCallLogs', async () => {
  const { state, api } = mount(persistence({ durable: true, pendingCount: 0 })); await tick()

  state.filterAppKeyword.value = '订单'
  state.filterEndpointKeyword.value = '/order/create'
  state.filterRequestKeyword.value = 'ORD-001'
  state.filterResponseKeyword.value = 'TRACE-99'
  state.filterStartTime.value = '2026-10-17T10:00'
  state.filterEndTime.value = '2026-10-17T12:00'
  expect(state.hasActiveFilters.value).toBe(true)

  state.onSearch()
  await tick()
  expect(api.listCallLogs).toHaveBeenLastCalledWith({
    appId: undefined,
    endpointId: undefined,
    outcome: 'all',
    appKeyword: '订单',
    endpointKeyword: '/order/create',
    payloadKeyword: undefined,
    requestKeyword: 'ORD-001',
    responseKeyword: 'TRACE-99',
    startTime: '2026-10-17T10:00',
    endTime: '2026-10-17T12:00',
    limit: 50,
    offset: 0,
  })

  state.onResetFilters()
  await tick()
  expect(state.hasActiveFilters.value).toBe(false)
  expect(api.listCallLogs).toHaveBeenLastCalledWith({
    appId: undefined,
    endpointId: undefined,
    outcome: 'all',
    appKeyword: undefined,
    endpointKeyword: undefined,
    payloadKeyword: undefined,
    requestKeyword: undefined,
    responseKeyword: undefined,
    startTime: undefined,
    endTime: undefined,
    limit: 50,
    offset: 0,
  })
})

const databaseStatus = (patch: Record<string, unknown> = {}) => ({ store: 'postgres', durable: true, failureCount: 0, droppedCount: 0,
  database: { ready: true, lastError: null, unshippedBytes: 0, lagMillis: 0, droppedCount: 0, full: false, onBufferFull: 'drop', ...patch } })

it('shows the database backlog and dropped logs instead of the file-journal wording', async () => {
  const { state } = mount(databaseStatus({ ready: true, lastError: 'SQLException: Connection refused', unshippedBytes: 3 * 1024 * 1024, droppedCount: 4 }))
  await tick()
  expect(state.persistenceWarning.value).toContain('日志库暂时写不进去')
  expect(state.persistenceWarning.value).toContain('3.0 MB')
  expect(state.persistenceWarning.value).toContain('4 条日志未保存')
  expect(state.persistenceWarning.value).not.toContain('等待保存')
})

it('caps page numbers at 10,000 records and keeps paging forward with the cursor', async () => {
  const page = (id: string, nextBefore: string) => normalizeCallLogsResult({ items: [{ id, outcome: 'success' }], total: 10000, totalCapped: true,
    nextBefore, limit: 50, offset: 0, range: { start: '2026-10-22T10:00:00+08:00', end: '2026-10-23T10:00:00+08:00', defaulted: true }, persistence: databaseStatus() })
  const listCallLogs = vi.fn(async () => page('first', 'c-1'))
  const { state } = mount(databaseStatus(), { listCallLogs })
  await tick()
  expect(state.totalLabel.value).toBe('1 万+')
  expect(state.jumpablePages.value).toBe(200)
  expect(state.rangeHint.value).toContain('最近 24 小时')

  state.onGoToPage(200); await tick()
  expect(listCallLogs).toHaveBeenLastCalledWith(expect.objectContaining({ offset: 9950, before: undefined }))
  listCallLogs.mockResolvedValueOnce(page('beyond', 'c-2'))
  state.onNextPage(); await tick()
  expect(state.currentPage.value).toBe(201)
  expect(listCallLogs).toHaveBeenLastCalledWith(expect.objectContaining({ offset: 0, before: 'c-1' }))
  listCallLogs.mockResolvedValueOnce(page('further', 'c-3'))
  state.onNextPage(); await tick()
  expect(listCallLogs).toHaveBeenLastCalledWith(expect.objectContaining({ before: 'c-2' }))
  state.onPrevPage(); await tick()
  expect(state.currentPage.value).toBe(201)
  expect(listCallLogs).toHaveBeenLastCalledWith(expect.objectContaining({ before: 'c-1' }))
  // 改筛选条件后游标作废，回到第 1 页。
  state.onSearch(); await tick()
  expect(state.currentPage.value).toBe(1)
  expect(listCallLogs).toHaveBeenLastCalledWith(expect.objectContaining({ offset: 0, before: undefined }))
})

it('loads the payload on demand for database rows and the full body only when asked', async () => {
  const deferred = normalizeCallLogsResult({ items: [{ id: 'db-1', at: '2026-10-23T10:00:00.123+08:00', outcome: 'success', payloadDeferred: true }], total: 1 }).items[0]
  const getCallLog = vi.fn(async (_id: string, _at: string, full?: boolean) => normalizeCallLogsResult({ items: [full
    ? { id: 'db-1', at: deferred.at, outcome: 'success', requestParams: { a: 1 }, responseBody: { data: 'x'.repeat(10) } }
    : { id: 'db-1', at: deferred.at, outcome: 'success', requestParams: { a: 1 }, responsePreview: '{"data":"xxx', responseTruncated: true, responseBytes: 200000 }] }).items[0])
  const { state } = mount(databaseStatus(), { getCallLog })
  await tick()
  await state.openDetail(deferred)
  expect(getCallLog).toHaveBeenCalledWith('db-1', '2026-10-23T10:00:00.123+08:00')
  expect(state.detailLog.value.responseTruncated).toBe(true)
  expect(state.detailLog.value.responsePreview).toContain('"data"')
  await state.loadFullDetail()
  expect(getCallLog).toHaveBeenLastCalledWith('db-1', deferred.at, true)
  expect(state.detailLog.value.responseBody).toEqual({ data: 'xxxxxxxxxx' })
  expect(state.detailLog.value.responseTruncated).toBe(false)

  // 文件模式的记录本身带报文，不再请求详情。
  getCallLog.mockClear()
  await state.openDetail(normalizeCallLogsResult({ items: [{ id: 'file-1', responseBody: { ok: true } }] }).items[0])
  expect(getCallLog).not.toHaveBeenCalled()
})

it('offers call stats only for the database store and loads them for the current time range', async () => {
  const statsBody = {
    range: { start: '2026-10-22T10:00:00+08:00', end: '2026-10-23T10:00:00+08:00', defaulted: false },
    rejections: { total: 7, byReason: { METHOD_NOT_ALLOWED: 2, NOT_FOUND: 5 }, byChannel: {}, byEndpoint: {}, rows: [] },
    largePayloadThresholdBytes: 65536,
    largePayloads: [],
  }
  const getCallLogStats = vi.fn(async () => statsBody)
  const file = mount(persistence({ durable: true, pendingCount: 0 }), { getCallLogStats })
  await tick()
  expect(file.state.statsAvailable.value).toBe(false)
  unmount?.(); unmount = undefined

  const { state } = mount(databaseStatus(), { getCallLogStats })
  await tick()
  expect(state.statsAvailable.value).toBe(true)
  state.filterStartTime.value = '2026-10-22T10:00'
  state.filterEndTime.value = '2026-10-23T10:00'
  state.toggleStats(); await tick()
  expect(getCallLogStats).toHaveBeenCalledWith({ startTime: '2026-10-22T10:00', endTime: '2026-10-23T10:00' })
  expect(state.rejectionReasons.value).toEqual([['NOT_FOUND', 5], ['METHOD_NOT_ALLOWED', 2]])
  expect(state.rejectionLabel('PROTOCOL_MISMATCH')).toBe('入口协议不符')
  expect(state.rejectionLabel('SOMETHING_NEW')).toBe('SOMETHING_NEW')
  // 统计打开时改筛选条件一起刷新。
  state.onSearch(); await tick()
  expect(getCallLogStats).toHaveBeenCalledTimes(2)
})

it('marks idempotent replays in the list and detail', () => {
  const [replay, plain] = normalizeCallLogsResult({ items: [
    { id: 'r', outcome: 'success', replayed: true, idempotencyKeyHash: 'a'.repeat(64) },
    { id: 'p', outcome: 'success' },
  ] }).items
  expect(replay.replayed).toBe(true)
  expect(replay.idempotencyKeyHash).toHaveLength(64)
  expect(plain.replayed).toBe(false)
  expect(plain.idempotencyKeyHash).toBe('')
})
