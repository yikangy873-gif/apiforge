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
const factory = new Function('context', `const { defineComponent, computed, ref, watch, onMounted, onBeforeUnmount, useRoute, useRouter, api, formatAuditTime, copyText, parseCallLogsQuery, serializeCallLogsQuery, createRequestSequenceGuard, computePagination, normalizePageBound, deriveAppOptions, deriveEndpointOptions, callLogPersistenceWarning, PAGE_SIZE } = context; const _defineComponent=defineComponent; const ScrollText={},RefreshCw={},ChevronLeft={},ChevronRight={},AlertCircle={},AlertTriangle={},Check={},Copy={},X={},Loader2={},UiSelect={}; ${code}; return component`)
const renderer = Vue.createRenderer<any, any>({ createElement: () => ({}), createText: () => ({}), createComment: () => ({}), insert: () => {}, remove: () => {}, setText: () => {}, setElementText: () => {}, patchProp: () => {}, parentNode: () => null, nextSibling: () => null })
const persistence = (patch: Record<string, unknown> = {}) => ({ durable: false, failureCount: 1, pendingCount: 2, pendingLimit: 100, droppedCount: 0, lastFailureAt: '2026-10-15T04:00:00Z', lastFailureCode: 'LOG_PERSIST_FAILED', ...patch })
const tick = async () => { await Promise.resolve(); await Vue.nextTick(); await Promise.resolve(); await Vue.nextTick() }
let unmount: (() => void) | undefined
afterEach(() => { unmount?.(); unmount = undefined; vi.unstubAllGlobals() })

function mount(status: Record<string, unknown>) {
  vi.stubGlobal('window', { addEventListener: vi.fn(), removeEventListener: vi.fn() })
  const api = { listApps: vi.fn(async () => []), listEndpoints: vi.fn(async () => []), listCallLogs: vi.fn(async () => normalizeCallLogsResult({ items: [{ id: 'log', outcome: 'success', requestId: 'req-one', durable: false }], total: 1, persistence: status })) }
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
