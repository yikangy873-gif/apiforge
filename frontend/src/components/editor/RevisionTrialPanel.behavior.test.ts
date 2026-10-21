import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from '@vue/compiler-sfc'
import { transformSync } from 'esbuild'
import { contractPayload } from '../../publishedContract'
import { validRevisionNumber, revisionVersion } from '../../revisionNumber'
import { trialCandidates, defaultSelectedRevision, formatRevisionTime } from '../../revisionState'
import { scriptRequiresExternalCalls } from '../../scriptResponse'

// Compile the actual setup code for client execution. Vitest's node SFC loader
// otherwise produces an SSR-only component, which cannot exercise interactions.
const descriptor = parse(readFileSync(new URL('./RevisionTrialPanel.vue', import.meta.url), 'utf8')).descriptor
const script = compileScript(descriptor, { id: 'trial-behavior', genDefaultAs: 'component' })
const code = transformSync(script.content, { loader: 'ts', format: 'esm' }).code.replace(/^import[\s\S]*?from ["'][^"']+["'];?\n/gm, '')
const makeComponent = new Function('context', `const { defineComponent, computed, ref, watch, onBeforeUnmount, api, contractPayload, validRevisionNumber, revisionVersion, trialCandidates, defaultSelectedRevision, formatRevisionTime, scriptRequiresExternalCalls } = context; const _defineComponent = defineComponent; const Database={},Play={},RotateCcw={},Copy={},Loader2={},CheckCircle2={},XCircle={},AlertTriangle={},Info={},CodeEditor={}; ${code}; return component`)
const api = { getRevision: vi.fn(), testRevision: vi.fn() }
const component = makeComponent({ ...Vue, api, contractPayload, validRevisionNumber, revisionVersion, trialCandidates, defaultSelectedRevision, formatRevisionTime, scriptRequiresExternalCalls })
const renderer = Vue.createRenderer<any, any>({
  createElement: () => ({}), createText: () => ({}), createComment: () => ({}), insert: () => {}, remove: () => {},
  setText: () => {}, setElementText: () => {}, patchProp: () => {}, parentNode: () => null, nextSibling: () => null,
})
const tick = async () => { await Promise.resolve(); await Vue.nextTick(); await Promise.resolve(); await Vue.nextTick() }
const deferred = () => { let resolve!: (value: any) => void; return { promise: new Promise<any>(r => { resolve = r }), resolve: (value: any) => resolve(value) } }
const rows = () => [
  { revisionId: 'a', revisionNumber: 1, published: true, currentDraft: false },
  { revisionId: 'b', revisionNumber: 2, published: false, currentDraft: false },
]
const detail = (id: string, method = 'POST') => ({
  revisionId: id, revisionNumber: id === 'a' ? 1 : 2, published: id === 'a', method, path: '/trial',
  successHttpStatus: 201, datasourceName: 'fixture', params: [], jsonExample: '{"q":"sample"}',
})
let unmount: (() => void) | undefined
function mount() {
  const props = Vue.reactive({ appId: 'app', endpointId: 'ep', currentDraftRevisionId: 'draft', revisions: rows() })
  let state: any
  const app = renderer.createApp({ setup: () => {
    state = component.setup(props, { expose: () => {}, emit: () => {} })
    return () => Vue.h('div')
  } })
  app.mount({}); unmount = () => app.unmount()
  return { props, state }
}
beforeEach(() => { api.getRevision.mockReset(); api.testRevision.mockReset(); api.getRevision.mockImplementation(async (_a, _e, id) => detail(id)) })
afterEach(() => { unmount?.(); unmount = undefined })

describe('revision trial interactions', () => {
  it('passes the selected historical execution budget separately from the business payload', async () => {
    api.getRevision.mockImplementation(async (_a, _e, id) => ({ ...detail(id), timeoutSec: 120 }))
    api.testRevision.mockResolvedValue({ outcome: 'passed', responsePreview: { status: 200, body: {} } })
    const { state } = mount(); await tick(); await state.runTrial()
    expect(api.testRevision.mock.calls[0][4]).toBe(120)
    expect(api.testRevision.mock.calls[0][3]).not.toHaveProperty('timeoutSec')
  })
  it('clears busy when switching versions and ignores late results', async () => {
    const pending = deferred(); api.testRevision.mockReturnValueOnce(pending.promise)
    const { state } = mount(); await tick(); void state.runTrial(); await tick()
    expect(state.trialBusy.value).toBe(true)
    await state.selectRevision('b'); await tick()
    pending.resolve({ outcome: 'passed', responsePreview: { status: 201, body: { old: true } } }); await tick()
    expect(state.trialBusy.value).toBe(false)
    expect(state.trialResult.value).toBeNull()
    api.testRevision.mockResolvedValueOnce({ outcome: 'unknown', durationMs: 0, responsePreview: { status: 500, body: { message: 'unknown' } } })
    await state.runTrial()
    expect(api.testRevision.mock.calls[1][2]).toBe('b')
    expect(state.trialOutcome.value).toBe('unknown')
    expect(state.trialDurationMs.value).toBe(0)
    expect(state.trialHttpStatus.value).toBe(500)
  })
  it('fills GET examples into Query and submits them', async () => {
    api.getRevision.mockImplementation(async (_a, _e, id) => detail(id, 'GET'))
    api.testRevision.mockResolvedValue({ outcome: 'passed', responsePreview: { status: 201, body: { q: 'sample' } } })
    const { state } = mount(); await tick(); state.fillExample()
    expect(JSON.parse(state.trialQueryText.value)).toEqual({ q: 'sample' })
    await state.runTrial()
    expect(api.testRevision.mock.calls[0][3]).toEqual({ payload: {}, headers: {}, query: { q: 'sample' } })
  })
  it('updates online status after another version is published', async () => {
    const { props, state } = mount(); await tick()
    props.revisions = rows().map(r => ({ ...r, published: r.revisionId === 'b' })); await tick()
    expect(state.detail.value.published).toBe(false)
  })
  it('clears pending requests for an empty list and for another endpoint', async () => {
    const pending = deferred(); api.getRevision.mockReturnValueOnce(pending.promise)
    const { props, state } = mount(); await tick()
    props.revisions = []; await tick(); pending.resolve(detail('a')); await tick()
    expect(state.detailLoading.value).toBe(false)
    expect(state.detail.value).toBeNull()
    props.endpointId = 'another'; props.revisions = rows(); await tick()
    expect(api.getRevision.mock.calls.at(-1)?.[1]).toBe('another')
  })
  it('formats label as 版本号待同步 when published is true even if currentDraft is true and revisionNumber is null', async () => {
    const { state } = mount(); await tick()
    expect(state.panelRevisionLabel({ revisionId: 'x', revisionNumber: null, currentDraft: true, published: true })).toBe('版本号待同步')
    expect(state.panelDetailTitle({ revisionId: 'x', revisionNumber: null, currentDraft: true, published: true })).toBe('版本号待同步 版本配置')
    expect(state.panelRevisionLabel({ revisionId: 'x', revisionNumber: null, currentDraft: true, published: false })).toBe('草稿')
    expect(state.panelDetailTitle({ revisionId: 'x', revisionNumber: null, currentDraft: true, published: false })).toBe('草稿配置')
  })
  it('captures allowExternalCalls so checked sends true, next trial defaults to false, and switching version resets authorization', async () => {
    const httpScript = 'def res = http.request([method: "GET", url: "https://example.com"])\nreturn res.body'
    api.getRevision.mockImplementation(async (_a, _e, id) => ({
      ...detail(id),
      responseScript: httpScript,
    }))
    api.testRevision.mockResolvedValue({
      outcome: 'passed',
      responsePreview: { status: 200, body: { ok: true } },
    })

    const { state } = mount()
    await tick()

    // 初始状态下 allowExternalCalls 为 false
    expect(state.allowExternalCalls.value).toBe(false)

    // 用户勾选允许本次外部 HTTP 调用
    state.allowExternalCalls.value = true
    expect(state.allowExternalCalls.value).toBe(true)

    // 1. 运行试跑：发送勾选的 true，且内部状态已重置为 false
    await state.runTrial()
    expect(api.testRevision).toHaveBeenCalledTimes(1)
    expect(api.testRevision.mock.calls[0][3].allowExternalCalls).toBe(true)
    expect(state.allowExternalCalls.value).toBe(false)

    // 2. 下一次试跑默认 false
    await state.runTrial()
    expect(api.testRevision).toHaveBeenCalledTimes(2)
    expect(api.testRevision.mock.calls[1][3].allowExternalCalls).toBe(false)
    expect(state.allowExternalCalls.value).toBe(false)

    // 3. 再次勾选后切版本：版本切换重置为 false
    state.allowExternalCalls.value = true
    expect(state.allowExternalCalls.value).toBe(true)

    await state.selectRevision('b')
    await tick()

    expect(state.selectedId.value).toBe('b')
    expect(state.allowExternalCalls.value).toBe(false)

    // 切换版本后执行试跑，发送重置后的 false
    await state.runTrial()
    expect(api.testRevision).toHaveBeenCalledTimes(3)
    expect(api.testRevision.mock.calls[2][2]).toBe('b')
    expect(api.testRevision.mock.calls[2][3].allowExternalCalls).toBe(false)
  })

  it('displays snapshot transport in revision detail, defaulting to HTTPS when missing', async () => {
    api.getRevision.mockImplementation(async (_a, _e, id) => ({
      ...detail(id),
      transport: id === 'a' ? 'both' : undefined,
    }))
    const { state } = mount()
    await tick()

    expect(state.detail.value?.transport).toBe('both')
    expect(state.formatTransport(state.detail.value?.transport)).toBe('HTTPS 和 HTTP')

    await state.selectRevision('b')
    await tick()
    expect(state.detail.value?.transport).toBeUndefined()
    expect(state.formatTransport(state.detail.value?.transport)).toBe('HTTPS')

    expect(state.formatTransport('http')).toBe('HTTP')
    expect(state.formatTransport('https')).toBe('HTTPS')
    expect(state.formatTransport(null)).toBe('HTTPS')
  })
})
