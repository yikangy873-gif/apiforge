import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from '@vue/compiler-sfc'
import { transformSync } from 'esbuild'
import { tableKey } from '../../tableContext'

const descriptor = parse(readFileSync(new URL('./TablePickerDialog.vue', import.meta.url), 'utf8')).descriptor
const script = compileScript(descriptor, { id: 'picker-behavior', genDefaultAs: 'component' })
const code = transformSync(script.content, { loader: 'ts', format: 'esm' }).code.replace(/^import[\s\S]*?from ["'][^"']+["'];?\n/gm, '')
const makeComponent = new Function(
  'context',
  `const { defineComponent, computed, ref, watch, onMounted, onBeforeUnmount, nextTick, createTableMetadataClient, tableKey } = context;
   const _defineComponent = defineComponent;
   const Database={}, Plus={}, X={}, Search={}, Loader2={}, RefreshCw={}, Check={};
   ${code};
   return component;`
)

const clients: any[] = []
const newClient = () => {
  const value = {
    listTables: vi.fn().mockResolvedValue({ tables: [], hasMore: false }),
    getStructure: vi.fn(),
    analyzeSql: vi.fn().mockResolvedValue({ status: 'valid', tables: [] }),
    cancelCatalog: vi.fn(),
    cancelAnalysis: vi.fn(),
    dispose: vi.fn()
  }
  clients.push(value)
  return value
}

const component = makeComponent({
  ...Vue,
  createTableMetadataClient: newClient,
  tableKey
})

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
  nextSibling: () => null
})

const tick = async () => {
  for (let i = 0; i < 5; i++) {
    await Promise.resolve()
    await Vue.nextTick()
  }
}

const deferred = () => {
  let resolve!: (value: any) => void
  let reject!: (err: any) => void
  const promise = new Promise<any>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

let unmount: (() => void) | undefined

function mount(initial = {}) {
  const props = Vue.reactive({
    open: true,
    datasourceId: 'ds-1' as string | null,
    datasourceSchema: 'public',
    modelValue: [] as { schema: string; name: string }[],
    ...initial
  })
  const emitted: { event: string; payload?: unknown }[] = []
  let state: any
  const app = renderer.createApp({
    setup: () => {
      state = component.setup(props, {
        expose: () => {},
        emit: (event: string, payload?: unknown) => {
          emitted.push({ event, payload })
        }
      })
      return () => Vue.h('div')
    }
  })
  app.mount({})
  unmount = () => app.unmount()
  return { state, props, emitted }
}

beforeEach(() => {
  clients.length = 0
  vi.useFakeTimers()
})

afterEach(() => {
  unmount?.()
  unmount = undefined
  vi.useRealTimers()
})

describe('TablePickerDialog interactions and behavior', () => {
  it('initializes draftSelection from modelValue on open', async () => {
    const { state } = mount({
      modelValue: [{ schema: 'public', name: 'users' }]
    })
    await tick()

    expect(state.draftSelection.value).toEqual([{ schema: 'public', name: 'users' }])
    expect(state.catalogSearch.value).toBe('')
    expect(state.catalogSchema.value).toBe('public')
  })

  it('catalog search requires explicit trigger and cancels pending requests on filter change', async () => {
    const { state } = mount()
    await tick()
    const api = clients.at(-1)

    // Typing does not trigger query
    state.catalogSearch.value = 'bfm_'
    await vi.advanceTimersByTimeAsync(500)
    await tick()
    expect(api.listTables).not.toHaveBeenCalled()
    expect(state.catalogFilterChanged.value).toBe(true)

    // Manual trigger triggers query
    const pending = deferred()
    api.listTables.mockReturnValueOnce(pending.promise)
    void state.onSearchTrigger(false)
    expect(api.listTables).toHaveBeenCalledTimes(1)

    // Changing search while pending cancels old request
    state.catalogSearch.value = 'users'
    expect(api.cancelCatalog).toHaveBeenCalled()
  })

  it('supports selecting and deselecting tables, and direct add candidate', async () => {
    const { state } = mount()
    await tick()

    // 1. Toggle selection
    state.toggleSelection({ schema: 'public', name: 'orders' })
    expect(state.isSelected({ schema: 'public', name: 'orders' })).toBe(true)
    expect(state.draftSelection.value).toEqual([{ schema: 'public', name: 'orders' }])

    // Toggle again deselects
    state.toggleSelection({ schema: 'public', name: 'orders' })
    expect(state.isSelected({ schema: 'public', name: 'orders' })).toBe(false)
    expect(state.draftSelection.value).toEqual([])

    // 2. Direct add candidate
    state.catalogSearch.value = 'ids_busi.bfm_area'
    expect(state.directAddCandidate.value).toEqual({
      schema: 'ids_busi',
      name: 'bfm_area',
      alreadySelected: false
    })

    state.addDirectTable()
    expect(state.isSelected({ schema: 'ids_busi', name: 'bfm_area' })).toBe(true)
    expect(state.directAddCandidate.value?.alreadySelected).toBe(true)
  })

  it('confirmSelection emits confirm and update:modelValue', async () => {
    const { state, emitted } = mount()
    await tick()

    state.draftSelection.value = [
      { schema: 'public', name: 'users' },
      { schema: 'public', name: 'roles' }
    ]

    state.confirmSelection()
    await tick()

    const confirmEvent = emitted.find(e => e.event === 'confirm')
    const updateEvent = emitted.find(e => e.event === 'update:modelValue')

    expect(confirmEvent?.payload).toEqual([
      { schema: 'public', name: 'users' },
      { schema: 'public', name: 'roles' }
    ])
    expect(updateEvent?.payload).toEqual([
      { schema: 'public', name: 'users' },
      { schema: 'public', name: 'roles' }
    ])
  })

  it('handles Escape key by emitting close', async () => {
    const { state, emitted } = mount()
    await tick()

    const preventDefault = vi.fn()
    state.handleKeydown({ key: 'Escape', preventDefault } as unknown as KeyboardEvent)

    expect(preventDefault).toHaveBeenCalled()
    expect(emitted.some(e => e.event === 'close')).toBe(true)
  })

  it('enforces 5-second cooldown on refresh trigger', async () => {
    const { state } = mount()
    await tick()
    const api = clients.at(-1)

    // First refresh triggers
    void state.onSearchTrigger(true)
    expect(api.listTables).toHaveBeenCalledTimes(1)
    expect(state.isCatalogCoolingDown.value).toBe(true)
    expect(state.catalogCooldownRemaining.value).toBeGreaterThanOrEqual(4)

    // Second refresh within cooldown is blocked
    void state.onSearchTrigger(true)
    expect(api.listTables).toHaveBeenCalledTimes(1)

    // Fast-forward cooldown
    await vi.advanceTimersByTimeAsync(5100)
    expect(state.isCatalogCoolingDown.value).toBe(false)
  })
})
