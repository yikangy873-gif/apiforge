import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as Vue from 'vue'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from '@vue/compiler-sfc'
import { transformSync } from 'esbuild'
import { createSqlAgentController } from '../../sqlAgent'
import { generateDraftUuid, extractGroovyScriptFromEnvelope } from '../../api/sqlAgent'
import { formatSql, formatGroovy } from '../../editorText'
import { highlightCodeToLines } from '../../codeHighlighter'

const descriptor = parse(readFileSync(new URL('./SqlAgentDrawer.vue', import.meta.url), 'utf8')).descriptor
const script = compileScript(descriptor, { id: 'sql-agent-drawer-behavior', genDefaultAs: 'component' })
const code = transformSync(script.content, { loader: 'ts', format: 'esm' }).code.replace(/^import[\s\S]*?from ["'][^"']+["'];?\n/gm, '')
const makeComponent = new Function(
  'context',
  `const {
     defineComponent, computed, ref, watch, onMounted, onUnmounted, nextTick,
     createSqlAgentController, generateDraftUuid,
     extractGroovyScriptFromEnvelope, formatSql, formatGroovy, highlightCodeToLines,
     useRouter
   } = context;
   const _defineComponent = defineComponent;
   const Sparkles={}, X={}, Database={}, CheckCircle2={}, AlertTriangle={}, AlertCircle={}, Copy={}, Check={}, ArrowRight={}, RefreshCw={}, Loader2={}, Send={}, Code2={}, Sliders={}, FileText={}, ChevronDown={}, ChevronUp={}, ArrowUpRight={}, Plus={}, SqlAgentChatPane={}, TableContextPanel={}, TablePickerDialog={};
   ${code};
   return component;`
)

const mockRouter = { push: vi.fn() }
const component = makeComponent({
  ...Vue,
  createSqlAgentController,
  generateDraftUuid,
  extractGroovyScriptFromEnvelope,
  formatSql,
  formatGroovy,
  highlightCodeToLines,
  useRouter: () => mockRouter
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
    body: mockBody,
    querySelector: vi.fn(() => null),
    querySelectorAll: vi.fn(() => [])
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

  it('table picker is closed by default, opens via openTablePicker, and handles add/remove tables via emit', async () => {
    const { state, emitted } = mount({
      open: true,
      form: {
        datasourceId: 'ds-1',
        selectedTables: [{ schema: 'public', name: 'users' }],
        agentContext: null
      }
    })
    await tick()

    // 1. Default: table picker dialog is closed
    expect(state.showTablePicker.value).toBe(false)
    expect(state.showTableManager.value).toBe(false)

    // 2. Open table picker
    state.openTablePicker()
    expect(state.showTablePicker.value).toBe(true)

    // 3. Confirm add tables emits update:selectedTables and closes dialog
    state.handleConfirmAddTables([{ schema: 'public', name: 'users' }, { schema: 'public', name: 'orders' }])
    await tick()

    expect(state.showTablePicker.value).toBe(false)
    const updateEvent = emitted.find(e => e.event === 'update:selectedTables')
    expect(updateEvent).toBeDefined()
    expect(updateEvent?.payload).toEqual([
      { schema: 'public', name: 'users' },
      { schema: 'public', name: 'orders' }
    ])

    // 4. Remove table directly from pills
    emitted.length = 0
    state.handleRemoveSelectedTable({ schema: 'public', name: 'users' })
    await tick()
    const removeEvent = emitted.find(e => e.event === 'update:selectedTables')
    expect(removeEvent).toBeDefined()
    expect(removeEvent?.payload).toEqual([])
  })

  it('go to test button blocks navigation when proposal is unapplied, and navigates after applied', async () => {
    const { state, emitted } = mount({ open: true })
    await tick()

    // 1. No proposal: isTestDisabled is false, allows navigating to current draft test
    expect(state.isTestDisabled.value).toBe(false)
    state.handleGoToTest()
    await tick()
    expect(emitted.some(e => e.event === 'goToTest')).toBe(true)
    expect(emitted.some(e => e.event === 'close')).toBe(true)

    // Reset emitted
    emitted.length = 0

    // 2. Set active unapplied proposal: test navigation MUST be disabled
    state.controller.activeProposal.value = {
      sql: 'SELECT * FROM bfm_user',
      parameters: [],
      requestExample: { json: '{}' },
      responseContract: { shape: 'rows', fields: [], envelope: null },
      outputFields: [],
      usedTables: [],
      changeSummary: []
    }
    state.controller.proposalBaselineSnapshot.value = state.controller.captureInputsBaseline()
    state.controller.conversation.isApplied.value = false
    await tick()

    expect(state.hasUnappliedProposal.value).toBe(true)
    expect(state.isTestDisabled.value).toBe(true)

    // Attempting to go to test while unapplied proposal exists is blocked
    state.handleGoToTest()
    await tick()
    expect(emitted.some(e => e.event === 'goToTest')).toBe(false)

    // 3. Once applied, test navigation is enabled
    state.controller.conversation.isApplied.value = true
    await tick()
    expect(state.isTestDisabled.value).toBe(false)

    state.handleGoToTest()
    await tick()
    expect(emitted.some(e => e.event === 'goToTest')).toBe(true)
    expect(emitted.some(e => e.event === 'close')).toBe(true)
  })

  it('closing and reopening dialog in same scope restores conversation messages in memory', async () => {
    const { state, props } = mount({ open: true })
    await tick()

    // Record message in conversation
    state.controller.conversation.recordUserTurn('按姓名查询员工')
    expect(state.controller.conversation.messages.value.length).toBe(1)

    // Close modal
    props.open = false
    await tick()

    // Reopen modal in same scope
    props.open = true
    await tick()

    // Conversation messages are preserved in memory
    expect(state.controller.conversation.messages.value.length).toBe(1)
    expect(state.controller.conversation.messages.value[0].content).toBe('按姓名查询员工')
  })

  describe('Unsaved Draft lifecycle and isolation in SqlAgentDrawer', () => {
    it('generates a stable draft:UUID when endpoint is null, and retains it across close/reopen', async () => {
      const { state, props } = mount({
        open: true,
        endpoint: null,
        statusData: { enabled: true, csrfToken: 'valid-csrf-token' },
        form: {
          datasourceId: 'ds-1',
          selectedTables: [{ schema: 'public', name: 'users' }],
          agentContext: null
        }
      })
      await tick()

      // Initial unsaved draft ID
      const initialEndpointId = state.resolvedEndpointId.value
      expect(initialEndpointId).toMatch(/^draft:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-4[0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$/)

      // Controller scope has the draft endpointId
      expect(state.controller.currentScope.value.endpointId).toBe(initialEndpointId)

      // Enter requirement
      state.controller.businessLogic.value = '查询活跃用户'
      expect(state.canGenerate.value).toBe(true)

      // Close modal
      props.open = false
      await tick()

      // Reopen modal: draft UUID MUST be preserved
      props.open = true
      await tick()

      expect(state.resolvedEndpointId.value).toBe(initialEndpointId)
      expect(state.controller.currentScope.value.endpointId).toBe(initialEndpointId)
      expect(state.controller.businessLogic.value).toBe('查询活跃用户')
    })

    it('transitions to real endpoint id on save and resets controller state / invalidates proposal', async () => {
      const { state, props } = mount({
        open: true,
        endpoint: null,
        statusData: { enabled: true, csrfToken: 'valid-csrf-token' },
        form: {
          datasourceId: 'ds-1',
          selectedTables: [],
          agentContext: null
        }
      })
      await tick()

      const draftId = state.resolvedEndpointId.value
      expect(draftId).toMatch(/^draft:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-4[0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$/)

      // Simulate an active proposal on the draft
      state.controller.activeProposal.value = {
        sql: 'SELECT * FROM products',
        parameters: [],
        requestExample: { json: '{}' },
        responseContract: { shape: 'rows', fields: [], envelope: null },
        outputFields: ['id'],
        usedTables: [],
        changeSummary: []
      }
      state.controller.currentTaskId.value = 'task-draft-old'
      await tick()

      // User saves endpoint in workbench -> props.endpoint acquired real id
      props.endpoint = { id: 'ep-saved-real', rowVersion: 1 } as any
      await tick()

      // resolvedEndpointId switches to real id
      expect(state.resolvedEndpointId.value).toBe('ep-saved-real')
      expect(state.controller.currentScope.value.endpointId).toBe('ep-saved-real')

      // Proposal and task are cleared / invalidated
      expect(state.controller.activeProposal.value).toBeNull()
      expect(state.controller.currentTaskId.value).toBe('')
    })

    it('generates a new isolated draft UUID when switching to another new endpoint form', async () => {
      const form1 = {
        datasourceId: 'ds-1',
        selectedTables: [],
        agentContext: null
      }
      const { state, props } = mount({
        open: true,
        endpoint: null,
        form: form1
      })
      await tick()

      const firstDraftId = state.resolvedEndpointId.value
      expect(firstDraftId).toMatch(/^draft:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-4[0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$/)

      // User switches to a different new endpoint (form reference changes)
      const form2 = {
        datasourceId: 'ds-2',
        selectedTables: [],
        agentContext: null
      }
      props.form = form2 as any
      await tick()

      const secondDraftId = state.resolvedEndpointId.value
      expect(secondDraftId).toMatch(/^draft:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-4[0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$/)
      expect(secondDraftId).not.toBe(firstDraftId)
      expect(state.controller.currentScope.value.endpointId).toBe(secondDraftId)
    })
  })

  it('Drawer生成SQL与继续修改均直接走生成路径，不再默认discuss', async () => {
    const { state } = mount({
      open: true,
      statusData: { enabled: true, models: [{ id: 'm1', name: 'Model 1' }] }
    })
    await tick()

    const genSpy = vi.spyOn(state.controller, 'generateTask').mockImplementation(vi.fn() as any)

    // 1. 生成 SQL -> 直接调用 generateTask
    state.handleGenerate('按名字查询员工')
    expect(genSpy).toHaveBeenCalledTimes(1)
    expect(genSpy).toHaveBeenCalledWith(expect.anything(), expect.objectContaining({ text: '按名字查询员工' }))

    // 2. 继续修改 -> 走相同单入口 generateTask
    state.handleGenerate('加上分页与排序')
    expect(genSpy).toHaveBeenCalledTimes(2)
    expect(genSpy).toHaveBeenCalledWith(expect.anything(), expect.objectContaining({ text: '加上分页与排序' }))
  })

  it('无新提案时回显真实草稿SQL、Groovy和参数，标识当前草稿且不能apply；只有responseTemplate无脚本时displayScript必须为空，不把JSON当Groovy；复制不能拿旧模板', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', {
      clipboard: { writeText }
    })

    const { state, props } = mount({
      open: true,
      form: {
        datasourceId: 'ds-1',
        sql: 'SELECT id, name FROM users WHERE role = :role',
        responseScript: 'def list = data.collect { [id: it.id] }\nreturn [users: list]',
        responseTemplate: '{"users": []}',
        params: [
          { name: 'role', type: 'string', required: true }
        ],
        selectedTables: [],
        agentContext: null
      }
    })
    await tick()

    // 1. 无新提案时回显真实草稿 SQL、Groovy 和参数，标识当前草稿且不能 apply
    expect(state.controller.activeProposal.value).toBeNull()
    expect(state.displaySql.value).toContain('role = :role')
    expect(state.displayScript.value).toContain('def list = data.collect')
    expect(state.parameterList.value).toEqual([
      { name: 'role', requestPath: 'role', valueType: 'string', required: true }
    ])
    expect(state.proposalStatusText.value).toBe('当前草稿/尚未生成新提案')
    expect(state.canApplyProposal.value).toBe(false)
    expect(state.hasUnappliedProposal.value).toBe(false)

    // 2. 有脚本时复制取真实 Groovy
    await state.handleCopyScript()
    expect(writeText).toHaveBeenCalledTimes(1)
    expect(writeText).toHaveBeenCalledWith(state.displayScript.value)

    writeText.mockClear()

    // 3. 只有 responseTemplate 无脚本时 displayScript 必须为空，不把 JSON 当 Groovy；复制不能拿旧模板
    props.form = {
      datasourceId: 'ds-1',
      sql: 'SELECT 1',
      responseScript: '',
      responseTemplate: '{"users": []}',
      params: [],
      selectedTables: [],
      agentContext: null
    }
    await tick()

    expect(state.displayScript.value).toBe('')
    await state.handleCopyScript()
    // 复制不应复制 responseTemplate
    expect(writeText).not.toHaveBeenCalled()
  })

  it('requestJson由公开form.jsonExample初始化，关重开同scope保留用户修改/显式清空；换scope隔离', async () => {
    const { state, props } = mount({
      open: true,
      endpoint: { id: 'ep-json-test', rowVersion: 1 },
      form: {
        datasourceId: 'ds-1',
        jsonExample: '{"name": "Alice"}',
        selectedTables: [],
        agentContext: null
      }
    })
    await tick()

    // 1. 由公开 form.jsonExample 初始化
    expect(state.controller.conversation.requestJson.value).toBe('{"name": "Alice"}')

    // 2. 用户在当前会话修改 requestJson
    state.controller.conversation.requestJson.value = '{"name": "Bob"}'

    // 关重开同 scope: 保留用户修改
    props.open = false
    await tick()
    props.open = true
    await tick()
    expect(state.controller.conversation.requestJson.value).toBe('{"name": "Bob"}')

    // 用户显式清空
    state.controller.conversation.requestJson.value = ''
    props.open = false
    await tick()
    props.open = true
    await tick()
    expect(state.controller.conversation.requestJson.value).toBe('')

    // 3. 换 scope 隔离（例如切换 endpoint）
    props.endpoint = { id: 'ep-json-scope2', rowVersion: 1 }
    props.form = {
      datasourceId: 'ds-1',
      jsonExample: '{"name": "Charlie"}',
      selectedTables: [],
      agentContext: null
    }
    await tick()

    // 新 scope 初始化为其自己的 jsonExample，而非旧 scope 的修改/清空
    expect(state.controller.conversation.requestJson.value).toBe('{"name": "Charlie"}')
  })

  it('确认生成/讨论过程中/新输入后不把历史提案误作可应用产物', async () => {
    const { state } = mount({
      open: true,
      endpoint: { id: 'ep-proposal-test', rowVersion: 1 },
      form: {
        datasourceId: 'ds-1',
        selectedTables: [],
        agentContext: null
      }
    })
    await tick()

    // 模拟存在一个已生成的历史提案
    state.controller.activeProposal.value = {
      sql: 'SELECT id FROM orders',
      parameters: [],
      requestExample: { json: '{}' },
      responseContract: { shape: 'rows', fields: [], envelope: null },
      outputFields: ['id'],
      usedTables: [],
      changeSummary: []
    }
    state.controller.proposalBaselineSnapshot.value = state.controller.captureInputsBaseline()
    state.controller.conversation.isApplied.value = false
    await tick()

    expect(state.canApplyProposal.value).toBe(true)

    // 1. 确认生成 / 讨论进行中 (isBusy = true): 不可应用
    state.controller.isBusy.value = true
    await tick()
    expect(state.canApplyProposal.value).toBe(false)
    state.controller.isBusy.value = false
    await tick()
    expect(state.canApplyProposal.value).toBe(true)

    // 2. 新输入后 (用户输入修改了需求 baseline): 提案过期，不可应用
    state.controller.businessLogic.value = '新的查询需求，改查订单详情'
    await tick()
    expect(state.isProposalExpired.value).toBe(true)
    expect(state.canApplyProposal.value).toBe(false)
    expect(state.proposalStatusText.value).toContain('提案已过期')
  })

  it('needs_clarification state: activeClarificationQuestions and activeTaskIdForChat are active, tables change empties questions and taskId, and old proposal is not applicable', async () => {
    const { state, props } = mount({
      open: true,
      form: {
        datasourceId: 'ds-1',
        sql: 'SELECT * FROM users',
        params: [],
        selectedTables: [{ schema: 'public', name: 'users' }],
        agentContext: null
      }
    })
    await tick()

    // 1. Simulate an existing ready proposal from round 1
    state.controller.activeProposal.value = {
      sql: 'SELECT id, name FROM users',
      parameters: [],
      requestExample: { json: '{}' },
      responseContract: { shape: 'rows', fields: [], envelope: null },
      outputFields: [],
      usedTables: [{ schema: 'public', name: 'users' }],
      changeSummary: []
    }
    state.controller.proposalBaselineSnapshot.value = state.controller.captureInputsBaseline()
    expect(state.canApplyProposal.value).toBe(true)

    // 2. A newer round produces needs_clarification
    state.controller.activeTask.value = {
      id: 'task-clarify-round-2',
      status: 'needs_clarification',
      result: {
        status: 'need_clarification',
        questions: [{ id: 'q1', text: '请指定筛选部门字段' }]
      }
    }
    state.controller.currentTaskId.value = 'task-clarify-round-2'
    state.controller.activeTaskBaseline.value = state.controller.captureInputsBaseline()
    await tick()

    // Under normal needs_clarification:
    // Old proposal must be expired and cannot apply
    expect(state.isProposalExpired.value).toBe(true)
    expect(state.canApplyProposal.value).toBe(false)
    // Clarification questions are non-empty and taskId matches currentTaskId
    expect(state.activeClarificationQuestions.value).toHaveLength(1)
    expect(state.activeClarificationQuestions.value[0].id).toBe('q1')
    expect(state.activeTaskIdForChat.value).toBe('task-clarify-round-2')

    // 3. User modifies selectedTables in form
    props.form.selectedTables = [{ schema: 'public', name: 'departments' }]
    await tick()

    // Clarification is expired due to table change:
    // activeClarificationQuestions becomes empty
    expect(state.controller.isClarificationExpired()).toBe(true)
    expect(state.activeClarificationQuestions.value).toEqual([])
    // activeTaskIdForChat becomes empty string (so child ChatPane renders read-only card)
    expect(state.activeTaskIdForChat.value).toBe('')
    // Old proposal remains unapplicable
    expect(state.canApplyProposal.value).toBe(false)
  })

  describe('Real component mount & template connection regression', () => {
    it('reliably mounts and renders SqlAgentDrawer with child SqlAgentChatPane and connected props', async () => {
      const { renderToString } = await import('@vue/server-renderer')
      const { default: SqlAgentDrawer } = await import('./SqlAgentDrawer.vue')

      const sampleEndpoint = {
        id: 'ep-regression-1',
        appId: 'app-reg-1',
        method: 'POST' as const,
        path: '/staff/query',
        name: '按手机号查员工',
        datasourceId: 'ds-reg-1',
        sql: 'SELECT * FROM bfm_staff',
        params: [{ name: 'phone', type: 'string', required: true, testValue: '13800000000' }],
        jsonExample: '{"phone":"13800000000"}',
        responseShape: 'array' as const,
        responseTemplate: '[]',
        responseEncoding: 'structured' as const,
        responseScript: '',
        rowVersion: 1,
        status: 'draft' as const,
        createdAt: '2026-10-16',
        updatedAt: '2026-10-16'
      }

      const sampleForm = {
        mode: 'script' as const,
        method: 'POST' as const,
        path: '/staff/query',
        name: '按手机号查员工',
        datasourceId: 'ds-reg-1',
        sql: 'SELECT * FROM bfm_staff',
        params: [{ name: 'phone', type: 'string', required: true, testValue: '13800000000' }],
        jsonExample: '{"phone":"13800000000"}',
        responseShape: 'array' as const,
        responseTemplate: '[]',
        responseEncoding: 'structured' as const,
        responseScript: '',
        selectedTables: [{ schema: 'ids_busi', name: 'bfm_staff' }],
        agentContext: undefined
      }

      const { createRouter, createMemoryHistory } = await import('vue-router')
      const router = createRouter({
        history: createMemoryHistory(),
        routes: [{ path: '/', component: { template: '<div></div>' } }, { path: '/model-services', component: { template: '<div></div>' } }]
      })

      const app = Vue.createSSRApp(SqlAgentDrawer, {
        open: true,
        appId: 'app-reg-1',
        endpoint: sampleEndpoint,
        form: sampleForm,
        datasourceName: '主业务库',
        datasourceSchema: 'ids_busi',
        statusData: {
          enabled: true,
          models: [{ id: 'glm-4', name: 'GLM-4' }]
        }
      })
      app.use(router)

      const html = await renderToString(app)

      // Verifies SqlAgentDrawer modal shell
      expect(html).toContain('sql-agent-modal')
      expect(html).toContain('SQL Agent')

      // Verifies child SqlAgentChatPane is actually mounted and rendered inside
      expect(html).toContain('chat-pane-root')
      expect(html).toContain('composer-container')
      expect(html).toContain('btn-generate-sql')
      expect(html).toContain('生成 SQL')
      expect(html).toContain('Ctrl/Cmd+Enter 生成 SQL')

      // Verifies empty state scope hint rendered
      expect(html).toContain('单表或 2–3 表 INNER 等值关联查询')
      expect(html).toContain('平面单对象')

      // Verifies right side SQL Preview column
      expect(html).toContain('col-sql-preview')
      expect(html).toContain('POSTGRESQL')
    })
  })
})
