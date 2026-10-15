import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from '@vue/compiler-sfc'
import { transformSync } from 'esbuild'
import { createSqlAgentController } from '../../sqlAgent'

const descriptor = parse(readFileSync(new URL('./SqlAgentDrawer.vue', import.meta.url), 'utf8')).descriptor
const script = compileScript(descriptor, { id: 'sql-agent-drawer-behavior', genDefaultAs: 'component' })
const code = transformSync(script.content, { loader: 'ts', format: 'esm' }).code.replace(/^import[\s\S]*?from ["'][^"']+["'];?\n/gm, '')
const makeComponent = new Function(
  'context',
  `const { defineComponent, computed, ref, watch, onMounted, onUnmounted, nextTick, createSqlAgentController } = context;
   const _defineComponent = defineComponent;
   const Sparkles={}, X={}, Database={}, CheckCircle2={}, AlertTriangle={}, AlertCircle={}, Copy={}, Check={}, ArrowRight={}, RefreshCw={}, Loader2={}, Send={}, Code2={}, Sliders={}, FileText={};
   ${code};
   return component;`
)

const component = makeComponent({ ...Vue, createSqlAgentController })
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

interface MockEvent {
  key: string
  shiftKey?: boolean
  defaultPrevented?: boolean
  preventDefault: () => void
  stopPropagation?: () => void
}

let unmount: (() => void) | undefined
let windowListeners: Record<string, Set<(e: any) => void>> = {}
let currentActiveElement: any = null

const mockBody = {
  tagName: 'BODY',
  focus: vi.fn()
}

function dispatchWindowKeydown(event: MockEvent) {
  const handlers = windowListeners['keydown']
  if (!handlers) return
  for (const handler of Array.from(handlers)) {
    handler(event)
  }
}

function mount(initialProps: Record<string, any> = {}) {
  const props = Vue.reactive({
    open: true,
    appId: 'app-test',
    endpoint: { id: 'ep-test', rowVersion: 1 } as any,
    form: {
      datasourceId: 'ds-1',
      selectedTables: [],
      agentContext: {
        userRequirements: { businessLogic: '', inputs: [], outputs: [] },
        schemaContext: { tables: [], relations: [] }
      }
    } as any,
    datasourceName: 'test-db',
    statusData: { enabled: true, models: [{ id: 'm1', name: 'Model 1' }] } as any,
    ...initialProps
  })

  const emitted: { event: string; payload?: any }[] = []
  let state: any

  const app = renderer.createApp({
    setup: () => {
      state = component.setup(props, {
        expose: () => {},
        emit: (event: string, payload?: any) => {
          emitted.push({ event, payload })
        }
      })
      return () => Vue.h('div')
    }
  })

  app.mount({})
  unmount = () => {
    app.unmount()
  }

  return { state, props, emitted }
}

beforeEach(() => {
  windowListeners = {}
  currentActiveElement = mockBody
  mockBody.focus.mockClear()

  vi.stubGlobal('window', {
    addEventListener: vi.fn((type: string, handler: any) => {
      if (!windowListeners[type]) windowListeners[type] = new Set()
      windowListeners[type].add(handler)
    }),
    removeEventListener: vi.fn((type: string, handler: any) => {
      windowListeners[type]?.delete(handler)
    }),
    dispatchEvent: vi.fn((e: any) => dispatchWindowKeydown(e))
  })

  vi.stubGlobal('document', {
    get activeElement() {
      return currentActiveElement
    },
    set activeElement(el: any) {
      currentActiveElement = el
    },
    body: mockBody
  })
})

afterEach(() => {
  unmount?.()
  unmount = undefined
  vi.unstubAllGlobals()
})

describe('SqlAgentDrawer keyboard interactions and focus management', () => {
  it('closes once on Escape when focus is on body (cancelled task removing active element)', async () => {
    const { emitted } = mount({ open: true })
    await tick()

    // Focus is on body (simulating cancel button v-if removal)
    currentActiveElement = mockBody

    const escapeEvent: MockEvent = {
      key: 'Escape',
      preventDefault: vi.fn()
    }
    dispatchWindowKeydown(escapeEvent)
    await tick()

    const closeEvents = emitted.filter(e => e.event === 'close')
    expect(closeEvents).toHaveLength(1)
  })

  it('does not respond to Escape when closed or after unmount', async () => {
    const { props, emitted } = mount({ open: true })
    await tick()

    // 1. Close dialog via prop
    props.open = false
    await tick()

    const escapeEvent1: MockEvent = {
      key: 'Escape',
      preventDefault: vi.fn()
    }
    dispatchWindowKeydown(escapeEvent1)
    await tick()

    expect(emitted.filter(e => e.event === 'close')).toHaveLength(0)

    // 2. Re-open then unmount
    props.open = true
    await tick()

    unmount?.()
    unmount = undefined
    await tick()

    const escapeEvent2: MockEvent = {
      key: 'Escape',
      preventDefault: vi.fn()
    }
    dispatchWindowKeydown(escapeEvent2)
    await tick()

    // Still no new close events after unmount
    expect(emitted.filter(e => e.event === 'close')).toHaveLength(0)
  })

  it('emits close only once when Escape is pressed while inside the dialog (no duplicate emit)', async () => {
    const { state, emitted } = mount({ open: true })
    await tick()

    const firstInput = { tagName: 'INPUT', focus: vi.fn() }
    currentActiveElement = firstInput

    // Simulate Escape keydown from inside the dialog:
    // If modal-backdrop also catches it, it must NOT double-emit close.
    const escapeEvent: MockEvent = {
      key: 'Escape',
      preventDefault: vi.fn()
    }

    // Modal-backdrop @keydown
    state.handleDialogKeydown?.(escapeEvent)
    // Bubbles to window
    dispatchWindowKeydown(escapeEvent)
    await tick()

    const closeEvents = emitted.filter(e => e.event === 'close')
    expect(closeEvents).toHaveLength(1)
  })

  it('maintains Tab focus trap wrapping from first to last (Shift+Tab) and last to first (Tab)', async () => {
    const { state } = mount({ open: true })
    await tick()

    const firstBtn = { id: 'first-btn', focus: vi.fn() }
    const middleInput = { id: 'middle-input', focus: vi.fn() }
    const lastBtn = { id: 'last-btn', focus: vi.fn() }

    state.dialogRef.value = {
      querySelectorAll: vi.fn(() => [firstBtn, middleInput, lastBtn]),
      querySelector: vi.fn(() => firstBtn)
    }

    // 1. Shift+Tab on first element wraps to last element
    currentActiveElement = firstBtn
    const shiftTabEvent: MockEvent = {
      key: 'Tab',
      shiftKey: true,
      preventDefault: vi.fn()
    }
    state.handleDialogKeydown(shiftTabEvent)
    expect(shiftTabEvent.preventDefault).toHaveBeenCalledTimes(1)
    expect(lastBtn.focus).toHaveBeenCalledTimes(1)

    // 2. Tab on last element wraps to first element
    currentActiveElement = lastBtn
    const tabEvent: MockEvent = {
      key: 'Tab',
      shiftKey: false,
      preventDefault: vi.fn()
    }
    state.handleDialogKeydown(tabEvent)
    expect(tabEvent.preventDefault).toHaveBeenCalledTimes(1)
    expect(firstBtn.focus).toHaveBeenCalledTimes(1)

    // 3. Tab on middle element does not wrap
    currentActiveElement = middleInput
    const normalTabEvent: MockEvent = {
      key: 'Tab',
      shiftKey: false,
      preventDefault: vi.fn()
    }
    state.handleDialogKeydown(normalTabEvent)
    expect(normalTabEvent.preventDefault).not.toHaveBeenCalled()
  })

  it('restores focus to previous active element on close', async () => {
    const previousButton = { id: 'launch-btn', focus: vi.fn() }
    currentActiveElement = previousButton

    const { props } = mount({ open: true })
    await tick()

    // Dialog was opened, previous active element was recorded
    // Now close dialog
    props.open = false
    await tick()

    expect(previousButton.focus).toHaveBeenCalledTimes(1)
  })
})
