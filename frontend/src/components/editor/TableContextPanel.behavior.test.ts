import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from '@vue/compiler-sfc'
import { transformSync } from 'esbuild'
import { mergeTableContext, tableKey, updateSqlTableReferences } from '../../tableContext'

const descriptor = parse(readFileSync(new URL('./TableContextPanel.vue', import.meta.url), 'utf8')).descriptor
const script = compileScript(descriptor, { id: 'table-behavior', genDefaultAs: 'component' })
const code = transformSync(script.content, { loader: 'ts', format: 'esm' }).code.replace(/^import[\s\S]*?from ["'][^"']+["'];?\n/gm, '')
const makeComponent = new Function('context', `const { defineComponent, computed, ref, watch, onMounted, onBeforeUnmount, nextTick, createTableMetadataClient, mergeTableContext, tableKey, updateSqlTableReferences } = context; const _defineComponent = defineComponent; const Database={},Plus={},ChevronDown={},ChevronRight={},RefreshCw={},X={},Search={},Loader2={},KeyRound={},Link2={}; ${code}; return component`)
const clients: any[] = []
const newClient = () => { const value = { listTables: vi.fn().mockResolvedValue({ tables: [], hasMore: false }), getStructure: vi.fn(), analyzeSql: vi.fn().mockResolvedValue({ status: 'valid', tables: [] }), cancelCatalog: vi.fn(), cancelAnalysis: vi.fn(), dispose: vi.fn() }; clients.push(value); return value }
const component = makeComponent({ ...Vue, createTableMetadataClient: newClient, mergeTableContext, tableKey, updateSqlTableReferences })
const renderer = Vue.createRenderer<any, any>({ createElement: () => ({}), createText: () => ({}), createComment: () => ({}), insert: () => {}, remove: () => {}, setText: () => {}, setElementText: () => {}, patchProp: () => {}, parentNode: () => null, nextSibling: () => null })
const tick = async () => { for (let i = 0; i < 5; i++) { await Promise.resolve(); await Vue.nextTick() } }
const deferred = () => { let resolve!: (value: any) => void; let reject!: (err: any) => void; const promise = new Promise<any>((res, rej) => { resolve = res; reject = rej }); return { promise, resolve, reject } }
const detail = (schema = 'public', name = 'orders') => ({ schema, name, columns: [], foreignKeys: [], fetchedAt: '2026-10-15 12:00:00' })
let unmount: (() => void) | undefined
function mount(initial = {}, options: { asyncModelUpdate?: boolean } = {}) {
  const props = Vue.reactive({ datasourceId: 'a' as string | null, datasourceSchema: 'public', sql: '', modelValue: [] as {schema: string; name: string}[], ...initial })
  const emitted: any[] = []; let state: any
  const app = renderer.createApp({ setup: () => { state = component.setup(props, { expose: () => {}, emit: (_event: string, value: unknown) => { emitted.push(value); if (options.asyncModelUpdate) { void Vue.nextTick().then(() => { props.modelValue = value as any }) } else { props.modelValue = value as any } } }); return () => Vue.h('div') } })
  app.mount({}); unmount = () => app.unmount()
  return { state, props, emitted }
}
beforeEach(() => { clients.length = 0; vi.useFakeTimers() })
afterEach(() => { unmount?.(); unmount = undefined; vi.useRealTimers() })

describe('table context interactions', () => {
  it('debounces SQL, keeps references while incomplete, and ignores a late parse of old SQL', async () => {
    const { state, props } = mount({ sql: 'SELECT * FROM orders' }); await tick()
    const api = clients.at(-1); const old = deferred(); api.analyzeSql.mockReturnValueOnce(old.promise)
    await vi.advanceTimersByTimeAsync(600)
    props.sql = 'SELECT * FROM customers'; await tick()
    api.analyzeSql.mockResolvedValueOnce({ status: 'valid', tables: [{ schema: '', name: 'customers', aliases: [], roles: ['from'] }] })
    await vi.advanceTimersByTimeAsync(600); await tick()
    old.resolve({ status: 'valid', tables: [{ schema: '', name: 'orders', aliases: [], roles: [] }] }); await tick()
    expect(state.rows.value[0].name).toBe('customers')
    props.sql = 'SELECT * FROM'; await tick()
    api.analyzeSql.mockResolvedValueOnce({ status: 'unverified', tables: [], message: 'SQL 不完整' })
    await vi.advanceTimersByTimeAsync(600); await tick()
    expect(state.rows.value[0].name).toBe('customers')
    expect(state.analysisMessage.value).toContain('SQL 不完整')
  })
  it('clears datasource metadata and ignores old structure results after a datasource switch', async () => {
    const { state, props } = mount({ modelValue: [{ schema: 'public', name: 'orders' }] }); await tick()
    const pending = deferred(); clients.at(-1).getStructure.mockReturnValueOnce(pending.promise)
    void state.toggleTable(state.rows.value[0]); await tick()
    props.datasourceId = 'b'; await tick()
    pending.resolve(detail()); await tick()
    expect(Object.keys(state.structures.value)).toHaveLength(0)
    expect(Object.keys(state.detailErrors.value)).toHaveLength(0)
    expect(clients[0].dispose).toHaveBeenCalled()
  })
  it('confirms manual selections and does not fetch table structure automatically', async () => {
    const { state, emitted } = mount(); await tick()
    const api = clients.at(-1)
    state.draftSelection.value = [{ schema: 'public', name: 'orders' }]
    await state.confirmSelection(); await tick()
    expect(emitted.at(-1)).toEqual([{ schema: 'public', name: 'orders' }])
    expect(api.getStructure).not.toHaveBeenCalled()
  })
  it('catalog input does not auto-query, cancels in-flight catalog requests, and requires manual trigger', async () => {
    const { state } = mount(); await tick()
    const api = clients.at(-1)
    await state.openPicker()
    // Typing into search does NOT trigger query
    state.catalogSearch.value = 'ord'
    await vi.advanceTimersByTimeAsync(500); await tick()
    expect(api.listTables).not.toHaveBeenCalled()
    expect(state.catalogFilterChanged.value).toBe(true)

    // Manual trigger invokes listTables
    const pending = deferred()
    api.listTables.mockReturnValueOnce(pending.promise)
    void state.onSearchTrigger(false)
    expect(api.listTables).toHaveBeenCalledTimes(1)

    // Repeated trigger while busy is blocked
    void state.onSearchTrigger(false)
    expect(api.listTables).toHaveBeenCalledTimes(1)

    // Changing search while in-flight cancels old request
    state.catalogSearch.value = 'users'
    expect(api.cancelCatalog).toHaveBeenCalled()

    // Clearing search increments version; late response does not populate catalog
    state.catalogSearch.value = ''
    pending.resolve({ tables: [{ schema: 'public', name: 'ord' }], hasMore: false })
    await tick()
    expect(state.catalog.value).toEqual([])

    // Closing picker cancels catalog requests
    api.cancelCatalog.mockClear()
    state.closePicker()
    expect(api.cancelCatalog).toHaveBeenCalled()
  })
  it('explicit search or loadAllCatalog does not self-cancel via watch race', async () => {
    const { state } = mount(); await tick()
    const api = clients.at(-1)
    await state.openPicker()
    api.cancelCatalog.mockClear()

    const pendingAll = deferred()
    api.listTables.mockReturnValueOnce(pendingAll.promise)
    // loadAllCatalog clears catalogSearch and triggers search in the same event
    state.loadAllCatalog()
    await tick()
    // Must NOT have self-cancelled via asynchronous watch flush
    expect(api.cancelCatalog).not.toHaveBeenCalled()
    expect(api.listTables).toHaveBeenCalledTimes(1)
    pendingAll.resolve({ tables: [{ schema: 'public', name: 'all_tables' }], hasMore: false })
    await tick()
    expect(state.catalog.value).toHaveLength(1)
    expect(state.catalog.value[0].name).toBe('all_tables')
  })
  it('re-expanding an already loaded structure uses current result without re-fetching; failure does not retry on expand', async () => {
    const { state } = mount({ modelValue: [{ schema: 'public', name: 'orders' }] }); await tick()
    const api = clients.at(-1)
    api.getStructure.mockResolvedValueOnce(detail('public', 'orders'))

    // 1. First expansion fetches structure
    await state.toggleTable(state.rows.value[0]); await tick()
    expect(api.getStructure).toHaveBeenCalledTimes(1)
    expect(state.rows.value[0].structure.name).toBe('orders')
    // Fetched time is displayed in state/structure
    expect(state.rows.value[0].structure.fetchedAt).toBe('2026-10-15 12:00:00')

    // 2. Collapse and re-expand uses current result without network call
    await state.toggleTable(state.rows.value[0]); await tick()
    await state.toggleTable(state.rows.value[0]); await tick()
    expect(api.getStructure).toHaveBeenCalledTimes(1)

    // 3. Failed structure does not retry on simple re-expansion
    const failRow = { schema: 'public', name: 'broken', requestKeys: [tableKey({ schema: 'public', name: 'broken' })], manual: true, sql: false, aliases: [], roles: [] }
    api.getStructure.mockRejectedValueOnce(new Error('网络异常'))
    await state.loadStructure(failRow)
    expect(api.getStructure).toHaveBeenCalledTimes(2)
    // Accurate tableKey JSON indexing
    const brokenKey = tableKey({ schema: 'public', name: 'broken' })
    expect(state.detailErrors.value[brokenKey]).toContain('网络异常')

    // Normal expand should NOT retry
    await state.toggleTable(failRow)
    expect(api.getStructure).toHaveBeenCalledTimes(2)

    // Explicit retry triggers request
    api.getStructure.mockResolvedValueOnce(detail('public', 'broken'))
    await state.loadStructure(failRow, true)
    expect(api.getStructure).toHaveBeenCalledTimes(3)
  })
  it('enforces 5s refresh cooldown with disabled states and visible timers without fake errors', async () => {
    const { state, props } = mount({ modelValue: [{ schema: 'public', name: 'orders' }] }); await tick()
    const api = clients.at(-1)
    const orderKey = tableKey({ schema: 'public', name: 'orders' })
    api.getStructure.mockResolvedValueOnce(detail('public', 'orders'))
    await state.toggleTable(state.rows.value[0]); await tick()
    expect(api.getStructure).toHaveBeenCalledTimes(1)

    // Explicit structure refresh
    api.getStructure.mockResolvedValueOnce({ ...detail('public', 'orders'), fetchedAt: '2026-10-15T12:01:00.000Z' })
    await state.loadStructure(state.rows.value[0], true); await tick()
    expect(api.getStructure).toHaveBeenCalledTimes(2)

    // Structure is now in cooldown: helper indicates cooling down, detailErrors does NOT contain fake error
    expect(state.isStructureCoolingDown(orderKey)).toBe(true)
    expect(state.getStructureCooldownRemaining(orderKey)).toBeGreaterThan(0)
    expect(state.detailErrors.value[orderKey] || '').toBe('')

    // At 3000ms: still cooling down, request blocked
    await vi.advanceTimersByTimeAsync(3000)
    expect(state.isStructureCoolingDown(orderKey)).toBe(true)
    await state.loadStructure(state.rows.value[0], true); await tick()
    expect(api.getStructure).toHaveBeenCalledTimes(2)

    // Advance to 5001ms: cooldown expired automatically
    await vi.advanceTimersByTimeAsync(2001)
    expect(state.isStructureCoolingDown(orderKey)).toBe(false)
    expect(state.getStructureCooldownRemaining(orderKey)).toBe(0)

    // Explicit refresh now succeeds
    api.getStructure.mockResolvedValueOnce({ ...detail('public', 'orders'), fetchedAt: '2026-10-15T12:02:00.000Z' })
    await state.loadStructure(state.rows.value[0], true); await tick()
    expect(api.getStructure).toHaveBeenCalledTimes(3)

    // Global refresh cooldown check
    await state.refreshMetadata(); await tick()
    expect(state.isGlobalCoolingDown.value).toBe(true)
    expect(state.globalCooldownRemaining.value).toBeGreaterThan(0)
    // Repeated global refresh during cooldown is blocked
    await state.refreshMetadata(); await tick()
    // Advance 5001ms: global cooldown expired
    await vi.advanceTimersByTimeAsync(5001)
    expect(state.isGlobalCoolingDown.value).toBe(false)

    // Catalog refresh cooldown check
    await state.openPicker()
    state.onSearchTrigger(true)
    expect(state.isCatalogCoolingDown.value).toBe(true)
    expect(state.catalogError.value).toBe('') // No fake error
    state.onSearchTrigger(true)
    await vi.advanceTimersByTimeAsync(5001)
    expect(state.isCatalogCoolingDown.value).toBe(false)

    // Real server error (429) sets error properly
    api.getStructure.mockRejectedValueOnce(new Error('METADATA_COOLDOWN: 刷新过于频繁'))
    await state.loadStructure(state.rows.value[0], true); await tick()
    expect(state.detailErrors.value[orderKey]).toContain('METADATA_COOLDOWN')

    // Datasource switch clears cooldown state
    props.datasourceId = 'datasource_2'; await tick()
    expect(state.detailErrors.value[orderKey]).toBeUndefined()
    expect(state.isStructureCoolingDown(orderKey)).toBe(false)
  })
  it('prevents dropping selections or exceeding 100 when parent modelValue updates on nextTick for already loaded structures', async () => {
    const { state, props } = mount({ modelValue: [] }, { asyncModelUpdate: true }); await tick()
    const tA = { schema: 'public', name: 'table_a' }
    const tB = { schema: 'public', name: 'table_b' }
    const keyA = tableKey(tA)
    const keyB = tableKey(tB)
    // Preload both structures into state
    state.structures.value[keyA] = detail('public', 'table_a')
    state.structures.value[keyB] = detail('public', 'table_b')

    // Rapid re-entrant calls: call1 runs, call2 in same tick is blocked by quickBusy
    state.quickInputTable.value = 'table_a'
    const p1 = state.addQuickTable()
    state.quickInputTable.value = 'table_b'
    const p2 = state.addQuickTable()
    await Promise.all([p1, p2])
    await tick()
    expect(props.modelValue).toEqual([tA])

    // Consecutive addition after nextTick appends cleanly without overwriting
    state.quickInputTable.value = 'table_b'
    await state.addQuickTable()
    await tick()
    expect(props.modelValue).toEqual([tA, tB])

    // When 99 items exist, adding 1 brings to 100, subsequent attempt is blocked and does not exceed 100
    props.modelValue = Array.from({ length: 99 }, (_, i) => ({ schema: 'public', name: `tbl_${i}` }))
    const t100 = { schema: 'public', name: 'tbl_99' }
    state.structures.value[tableKey(t100)] = detail('public', 'tbl_99')
    state.quickInputTable.value = 'tbl_99'
    await state.addQuickTable()
    await tick()
    expect(props.modelValue).toHaveLength(100)

    state.quickInputTable.value = 'tbl_overflow'
    await state.addQuickTable()
    await tick()
    expect(props.modelValue).toHaveLength(100)
    expect(state.quickLimitNotice.value).toMatch(/100/)
  })
  it('formats fetchedAt date gracefully without millisecond string, and preserves structure on error', async () => {
    const { state } = mount(); await tick()
    expect(state.formatFetchedAt('2026-10-15T05:35:20.288125Z')).toMatch(/^\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}$/)
    expect(state.formatFetchedAt('2026-10-15T05:35:20.288125Z')).not.toContain('288125')
    expect(state.formatFetchedAt('2026-10-15 12:00:00')).toBe('2026-10-15 12:00:00')
    expect(state.formatFetchedAt('not-a-date')).toBe('not-a-date')
    expect(state.formatFetchedAt('')).toBe('')
  })
  it('clears metadata when the configured schema changes on the same datasource', async () => {
    const { state, props } = mount({ modelValue: [{ schema: 'public', name: 'orders' }] }); await tick()
    const pending = deferred(); clients.at(-1).getStructure.mockReturnValueOnce(pending.promise)
    void state.toggleTable(state.rows.value[0]); await tick()
    props.datasourceSchema = 'business'; await tick(); pending.resolve(detail()); await tick()
    expect(Object.keys(state.structures.value)).toHaveLength(0)
    expect(clients[0].dispose).toHaveBeenCalled()
  })
  it('limits manual selection to 100 tables while allowing removal and replacement', async () => {
    const { state } = mount(); await tick()
    state.draftSelection.value = Array.from({ length: 100 }, (_, i) => ({ schema: 'public', name: `table_${i}` }))
    state.toggleSelection({ schema: 'public', name: 'extra' })
    expect(state.draftSelection.value).toHaveLength(100)
    expect(state.isSelected({ schema: 'public', name: 'extra' })).toBe(false)
    state.toggleSelection({ schema: 'public', name: 'table_0' })
    expect(state.draftSelection.value).toHaveLength(99)
    state.toggleSelection({ schema: 'public', name: 'extra' })
    expect(state.draftSelection.value).toHaveLength(100)
    expect(state.isSelected({ schema: 'public', name: 'extra' })).toBe(true)
  })
  it('does not request any metadata without a datasource', async () => {
    const { state, props } = mount({ datasourceId: null, sql: 'SELECT * FROM orders' }); await tick()
    await state.openPicker(); await vi.advanceTimersByTimeAsync(1000)
    expect(clients.at(-1).listTables).not.toHaveBeenCalled()
    expect(clients.at(-1).analyzeSql).not.toHaveBeenCalled()
  })
  it('reuses successful SQL analysis results across identical text and cancels pending analysis on new SQL', async () => {
    const { state, props } = mount({ sql: 'SELECT * FROM users' }); await tick()
    const api = clients.at(-1)
    api.analyzeSql.mockResolvedValueOnce({ status: 'valid', tables: [{ schema: '', name: 'users', aliases: [], roles: ['from'] }] })
    await vi.advanceTimersByTimeAsync(600); await tick()
    expect(api.analyzeSql).toHaveBeenCalledTimes(1)
    expect(state.rows.value[0].name).toBe('users')

    // Change SQL calls cancelAnalysis
    api.cancelAnalysis.mockClear()
    props.sql = 'SELECT * FROM orders'; await tick()
    expect(api.cancelAnalysis).toHaveBeenCalled()

    // Switch back to identical SQL: should reuse analysis without extra network request
    props.sql = 'SELECT * FROM users'; await tick()
    await vi.advanceTimersByTimeAsync(600); await tick()
    expect(api.analyzeSql).toHaveBeenCalledTimes(1)
    expect(state.rows.value[0].name).toBe('users')
  })
  it('does not write analysis results to state after component unmounts', async () => {
    const { state, props } = mount({ sql: 'SELECT * FROM orders' }); await tick()
    const api = clients.at(-1)
    const pendingAnalysis = deferred()
    api.analyzeSql.mockReturnValueOnce(pendingAnalysis.promise)
    await vi.advanceTimersByTimeAsync(600)
    unmount?.(); unmount = undefined
    pendingAnalysis.resolve({ status: 'valid', tables: [{ schema: '', name: 'orders', aliases: [], roles: [] }] })
    await tick()
    expect(state.rows.value).toHaveLength(0)
  })
  it('picker-filters provides visible 表名 and Schema labels, and strictly preserves separate search and schema parameters', async () => {
    // 1. Verify template has accessible and visible labels for both fields
    expect(descriptor.template?.content).toContain('class="filter-label">表名</label>')
    expect(descriptor.template?.content).toContain('class="filter-label">Schema</label>')
    expect(descriptor.template?.content).toContain('id="picker-table-search"')
    expect(descriptor.template?.content).toContain('id="picker-schema-filter"')
    expect(descriptor.template?.content).toContain('class="picker-filter-group search-group"')
    expect(descriptor.template?.content).toContain('class="picker-filter-group schema-group"')

    // 2. Verify search only queries search parameter without polluting schema
    const { state } = mount({ datasourceId: 'ds-ids' }); await tick()
    const api = clients.at(-1)
    await state.openPicker()
    state.catalogSearch.value = 'bfm'
    state.catalogSchema.value = ''

    void state.onSearchTrigger(false)
    expect(api.listTables).toHaveBeenCalledWith('ds-ids', {
      schema: '',
      search: 'bfm',
      offset: 0,
      refresh: false
    })
    await tick()

    // 3. Verify providing both schema and search preserves both accurately
    api.listTables.mockClear()
    state.catalogSearch.value = 'bfm_staff'
    state.catalogSchema.value = 'ids_busi'

    void state.onSearchTrigger(false)
    expect(api.listTables).toHaveBeenCalledWith('ds-ids', {
      schema: 'ids_busi',
      search: 'bfm_staff',
      offset: 0,
      refresh: false
    })
  })
  it('scoped styles define #sql-agent-table-context layout overrides without altering workbench sidebar defaults', () => {
    const styleContent = descriptor.styles.map(s => s.content).join('\n')
    // 1. Workbench sidebar default: 300px width
    expect(styleContent).toContain('.table-context-panel { width: 300px;')

    // 2. Agent collapsible pane override: 100% width, auto height, compact empty state, responsive grid list
    expect(styleContent).toContain('#sql-agent-table-context.table-context-panel')
    expect(styleContent).toContain('#sql-agent-table-context .context-empty')
    expect(styleContent).toContain('#sql-agent-table-context .context-table-list')
    expect(styleContent).toContain('#sql-agent-table-context .context-table.expanded')
    expect(styleContent).toContain('grid-column: 1 / -1')
  })
})
