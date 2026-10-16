import { describe, it, expect, vi } from 'vitest'
import * as Vue from 'vue'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from '@vue/compiler-sfc'
import { transformSync } from 'esbuild'

const descriptor = parse(readFileSync(new URL('./SqlAgentChatPane.vue', import.meta.url), 'utf8')).descriptor
const script = compileScript(descriptor, { id: 'sql-agent-chat-pane-test', genDefaultAs: 'component' })
const code = transformSync(script.content, { loader: 'ts', format: 'esm' }).code.replace(/^import[\s\S]*?from ["'][^"']+["'];?\n/gm, '')
const makeComponent = new Function(
  'context',
  `const { defineComponent, computed, ref, watch, nextTick } = context;
   const _defineComponent = defineComponent;
   const Sparkles={}, Send={}, RefreshCw={}, Loader2={}, AlertCircle={}, CheckCircle2={}, ChevronDown={}, ChevronRight={}, FileCode={}, CornerDownLeft={}, RotateCcw={}, SqlAgentJsonExamples={};
   ${code};
   return component;`
)

const component = makeComponent(Vue)

describe('SqlAgentChatPane keyboard and composition behavior', () => {
  function mountPane(propsInit: Record<string, any> = {}) {
    const props = Vue.reactive({
      messages: [],
      businessLogic: '',
      inputsList: [],
      outputsList: [],
      relationsList: [],
      requestJson: '',
      responseJson: '',
      isBusy: false,
      isCreating: false,
      cancelling: false,
      taskError: null,
      taskErrorCode: null,
      taskRequestId: null,
      clarificationQuestions: [],
      clarificationAnswers: {},
      canSend: true,
      activeTaskStatus: undefined,
      lastReadyTaskId: undefined,
      canRefine: false,
      composerText: '',
      currentTaskId: undefined,
      canRetryPending: false,
      canRetryPolling: false,
      ...propsInit
    })

    const emitted: { event: string; payload?: any }[] = []
    let state: any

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
    return { state, props, emitted, unmount: () => app.unmount() }
  }

  it('Enter key alone does NOT trigger send (allows multiline newline)', () => {
    const { state, props, emitted } = mountPane({ composerText: 'line 1' })

    const enterEvent = {
      key: 'Enter',
      ctrlKey: false,
      metaKey: false,
      isComposing: false,
      preventDefault: vi.fn()
    } as unknown as KeyboardEvent

    state.handleKeyDown(enterEvent)
    expect(enterEvent.preventDefault).not.toHaveBeenCalled()
    expect(emitted.filter(e => e.event === 'send')).toHaveLength(0)
    expect(props.composerText).toBe('line 1')
  })

  it('Ctrl+Enter or Cmd+Enter triggers send with controlled composerText and retains input on client', () => {
    const { state, props, emitted } = mountPane({ composerText: '按员工编号查询' })

    const ctrlEnterEvent = {
      key: 'Enter',
      ctrlKey: true,
      metaKey: false,
      isComposing: false,
      preventDefault: vi.fn()
    } as unknown as KeyboardEvent

    state.handleKeyDown(ctrlEnterEvent)
    expect(ctrlEnterEvent.preventDefault).toHaveBeenCalled()
    const sendEvents = emitted.filter(e => e.event === 'send')
    expect(sendEvents).toHaveLength(1)
    expect(sendEvents[0].payload).toBe('按员工编号查询')
    // Composer text is retained on client (only cleared upon server creation confirmation)
    expect(props.composerText).toBe('按员工编号查询')
  })

  it('does NOT trigger send during IME composition even with Ctrl/Cmd+Enter', () => {
    const { state, props, emitted } = mountPane({ composerText: '输入法组字中' })
    state.isComposing.value = true

    const cmdEnterEvent = {
      key: 'Enter',
      ctrlKey: false,
      metaKey: true,
      isComposing: true,
      preventDefault: vi.fn()
    } as unknown as KeyboardEvent

    state.handleKeyDown(cmdEnterEvent)
    expect(cmdEnterEvent.preventDefault).not.toHaveBeenCalled()
    expect(emitted.filter(e => e.event === 'send')).toHaveLength(0)
    expect(props.composerText).toBe('输入法组字中')
  })

  it('emits refine when canRefine is true, and send when canRefine is false', () => {
    const { state: state1, emitted: emitted1 } = mountPane({
      lastReadyTaskId: 'ready-task-42',
      canRefine: true,
      composerText: '改成模糊查询'
    })

    const ctrlEnterEvent = {
      key: 'Enter',
      ctrlKey: true,
      metaKey: false,
      isComposing: false,
      preventDefault: vi.fn()
    } as unknown as KeyboardEvent

    state1.handleKeyDown(ctrlEnterEvent)
    expect(emitted1.filter(e => e.event === 'refine')).toHaveLength(1)
    expect(emitted1.filter(e => e.event === 'refine')[0].payload).toBe('改成模糊查询')
    expect(emitted1.filter(e => e.event === 'send')).toHaveLength(0)

    // When canRefine is false (e.g. tables changed or proposal applied)
    const { state: state2, emitted: emitted2 } = mountPane({
      lastReadyTaskId: 'ready-task-42',
      canRefine: false,
      composerText: '加上部门表'
    })

    state2.handleKeyDown(ctrlEnterEvent)
    expect(emitted2.filter(e => e.event === 'send')).toHaveLength(1)
    expect(emitted2.filter(e => e.event === 'send')[0].payload).toBe('加上部门表')
    expect(emitted2.filter(e => e.event === 'refine')).toHaveLength(0)
  })

  it('clicking a suggestion chip emits update:composerText', () => {
    const { state, emitted } = mountPane()
    state.handleApplySuggestion('改成模糊查询')
    const updateEvents = emitted.filter(e => e.event === 'update:composerText')
    expect(updateEvents).toHaveLength(1)
    expect(updateEvents[0].payload).toBe('改成模糊查询')
  })

  it('handleRetry emits retryPending when canRetryPending is true', () => {
    const { state, emitted } = mountPane({
      taskError: '创建失败 (503)',
      canRetryPending: true,
      canRetryPolling: false
    })
    state.handleRetry()
    expect(emitted.filter(e => e.event === 'retryPending')).toHaveLength(1)
    expect(emitted.filter(e => e.event === 'retryPolling')).toHaveLength(0)
  })

  it('handleRetry emits retryPolling when canRetryPolling is true', () => {
    const { state, emitted } = mountPane({
      taskError: '轮询网络异常',
      canRetryPending: false,
      canRetryPolling: true
    })
    state.handleRetry()
    expect(emitted.filter(e => e.event === 'retryPolling')).toHaveLength(1)
    expect(emitted.filter(e => e.event === 'retryPending')).toHaveLength(0)
  })

  it('handleRetry does nothing on terminal model failure', () => {
    const { state, emitted } = mountPane({
      taskError: '模型生成失败：无法满足约束',
      canRetryPending: false,
      canRetryPolling: false
    })
    state.handleRetry()
    expect(emitted.filter(e => e.event === 'retryPending')).toHaveLength(0)
    expect(emitted.filter(e => e.event === 'retryPolling')).toHaveLength(0)
  })

  it('isolates role classes to message-user/message-assistant to avoid colliding with global .user', () => {
    // 1. Template isolation: ensure :class="`message-${msg.role}`" is used, NOT :class="msg.role"
    expect(descriptor.template?.content).toContain(':class="`message-${msg.role}`"')
    expect(descriptor.template?.content).not.toMatch(/class="message-wrapper"\s+:class="msg\.role"/)

    // 2. Scoped styles isolation: ensure updated selectors exist and legacy conflicting selectors are gone
    const styleContent = descriptor.styles.map(s => s.content).join('\n')
    expect(styleContent).toContain('.message-wrapper.message-user')
    expect(styleContent).toContain('.message-wrapper.message-assistant')
    expect(styleContent).toContain('.message-wrapper.message-system')
    expect(styleContent).not.toMatch(/\.message-wrapper\.user\b/)
    expect(styleContent).not.toMatch(/\.message-wrapper\.assistant\b/)

    // 3. Ensure self-adaptation and wrapping styles are defined
    expect(styleContent).toContain('min-width: 0;')
    expect(styleContent).toContain('overflow-wrap: anywhere;')
  })

  it('renders messages with isolated classes and preserves message order and conversation behavior', async () => {
    const { renderToString } = await import('@vue/server-renderer')
    const { default: SqlAgentChatPane } = await import('./SqlAgentChatPane.vue')

    const html = await renderToString(
      Vue.createSSRApp(SqlAgentChatPane, {
        messages: [
          { id: 'msg-1', role: 'user', content: '查询近30天订单总金额', timestamp: 1000 },
          { id: 'msg-2', role: 'assistant', content: '已为你生成 SQL 配置草稿', timestamp: 2000 },
          { id: 'msg-3', role: 'system', content: '已自动对齐表结构', timestamp: 3000 }
        ],
        businessLogic: '',
        inputsList: [],
        outputsList: [],
        relationsList: [],
        requestJson: '',
        responseJson: '',
        isBusy: false,
        isCreating: false,
        cancelling: false,
        taskError: null,
        taskErrorCode: null,
        taskRequestId: null,
        clarificationAnswers: {},
        canSend: true,
        composerText: ''
      })
    )

    // Extract class lists of all message-wrapper elements
    const wrapperClasses = [...html.matchAll(/class="([^"]*message-wrapper[^"]*)"/g)].map(m => m[1].split(/\s+/))
    expect(wrapperClasses).toHaveLength(3)

    // First message is user: has message-wrapper and message-user, but NOT standalone "user" class
    expect(wrapperClasses[0]).toContain('message-wrapper')
    expect(wrapperClasses[0]).toContain('message-user')
    expect(wrapperClasses[0]).not.toContain('user')
    expect(html).toContain('查询近30天订单总金额')

    // Second message is assistant: has message-wrapper and message-assistant, but NOT standalone "assistant" class
    expect(wrapperClasses[1]).toContain('message-wrapper')
    expect(wrapperClasses[1]).toContain('message-assistant')
    expect(wrapperClasses[1]).not.toContain('assistant')
    expect(html).toContain('已为你生成 SQL 配置草稿')

    // Third message is system: has message-wrapper and message-system
    expect(wrapperClasses[2]).toContain('message-wrapper')
    expect(wrapperClasses[2]).toContain('message-system')
    expect(html).toContain('已自动对齐表结构')

    // Message order is preserved: msg-1 then msg-2 then msg-3
    const userIndex = html.indexOf('查询近30天订单总金额')
    const assistantIndex = html.indexOf('已为你生成 SQL 配置草稿')
    const systemIndex = html.indexOf('已自动对齐表结构')
    expect(userIndex).toBeGreaterThan(-1)
    expect(assistantIndex).toBeGreaterThan(userIndex)
    expect(systemIndex).toBeGreaterThan(assistantIndex)
  })

  it('renders historical clarification card with user answers and whitespace preserved, without placeholder', async () => {
    const { renderToString } = await import('@vue/server-renderer')
    const { default: SqlAgentChatPane } = await import('./SqlAgentChatPane.vue')

    const html = await renderToString(
      Vue.createSSRApp(SqlAgentChatPane, {
        messages: [
          {
            id: 'asst-1',
            role: 'assistant',
            content: '请确认以下规则：',
            timestamp: 1000,
            status: 'needs_clarification',
            taskId: 'task-h1',
            questions: [{ id: 'q_rule', text: '是否包含停用人员？' }],
            answeredQuestions: { q_rule: '不包含停用人员\n仅在职人员' }
          }
        ],
        businessLogic: '',
        inputsList: [],
        outputsList: [],
        relationsList: [],
        requestJson: '',
        responseJson: '',
        isBusy: false,
        isCreating: false,
        cancelling: false,
        taskError: null,
        taskErrorCode: null,
        taskRequestId: null,
        clarificationAnswers: {},
        canSend: true,
        composerText: '',
        currentTaskId: 'task-h2' // different from task-h1 -> historical
      })
    )

    expect(html).toContain('历史规则澄清（只读）')
    expect(html).toContain('是否包含停用人员？')
    expect(html).toContain('不包含停用人员\n仅在职人员')
    expect(html).not.toContain('（已回答或已过期）')

    // Style checks for white-space: pre-wrap on clarification-answered-text
    const styleContent = descriptor.styles.map(s => s.content).join('\n')
    expect(styleContent).toContain('.clarification-answered-text')
    expect(styleContent).toContain('white-space: pre-wrap;')
  })

  it('renders empty historical clarification without placeholder text and does not fabricate answer', async () => {
    const { renderToString } = await import('@vue/server-renderer')
    const { default: SqlAgentChatPane } = await import('./SqlAgentChatPane.vue')

    const html = await renderToString(
      Vue.createSSRApp(SqlAgentChatPane, {
        messages: [
          {
            id: 'asst-empty',
            role: 'assistant',
            content: '请确认以下规则：',
            timestamp: 1000,
            status: 'needs_clarification',
            taskId: 'task-unanswered',
            questions: [{ id: 'q_empty', text: '历史未填写的规则？' }]
          }
        ],
        businessLogic: '',
        inputsList: [],
        outputsList: [],
        relationsList: [],
        requestJson: '',
        responseJson: '',
        isBusy: false,
        isCreating: false,
        cancelling: false,
        taskError: null,
        taskErrorCode: null,
        taskRequestId: null,
        clarificationAnswers: {},
        canSend: true,
        composerText: '',
        currentTaskId: 'task-active-now' // historical
      })
    )

    expect(html).toContain('历史规则澄清（只读）')
    expect(html).toContain('历史未填写的规则？')
    expect(html).not.toContain('（已回答或已过期）')
  })

  it('keeps active clarification card editable while typing draft answers without premature locking', async () => {
    const { renderToString } = await import('@vue/server-renderer')
    const { default: SqlAgentChatPane } = await import('./SqlAgentChatPane.vue')

    const html = await renderToString(
      Vue.createSSRApp(SqlAgentChatPane, {
        messages: [
          {
            id: 'asst-active',
            role: 'assistant',
            content: '请确认以下规则：',
            timestamp: 1000,
            status: 'needs_clarification',
            taskId: 'task-current-round',
            questions: [{ id: 'q_live', text: '确认金额单位？' }]
          }
        ],
        businessLogic: '',
        inputsList: [],
        outputsList: [],
        relationsList: [],
        requestJson: '',
        responseJson: '',
        isBusy: false,
        isCreating: false,
        cancelling: false,
        taskError: null,
        taskErrorCode: null,
        taskRequestId: null,
        clarificationAnswers: { q_live: '元（精确到分）' },
        canSend: true,
        composerText: '',
        currentTaskId: 'task-current-round' // active task
      })
    )

    // Header says 规则澄清 (not 只读)
    expect(html).toContain('规则澄清')
    expect(html).not.toContain('历史规则澄清（只读）')
    // Renders editable input with draft answer
    expect(html).toContain('class="clarification-input"')
    expect(html).toContain('元（精确到分）')
    // Submit button is present
    expect(html).toContain('提交回答并继续')
    expect(html).not.toContain('（已回答或已过期）')
  })

  it('renders "确认并生成" button and emits generate on click', async () => {
    const { state, emitted } = mountPane({
      composerText: '',
      canGenerateProposal: true,
      hasConfirmedDiscussion: true
    })

    expect(state.handleConfirmAndGenerate).toBeDefined()
    state.handleConfirmAndGenerate()

    const genEvents = emitted.filter(e => e.event === 'generate')
    expect(genEvents).toHaveLength(1)
  })

  it('renders discussed assistant message with textContent, preserving newlines and without v-html', async () => {
    const { renderToString } = await import('@vue/server-renderer')
    const { default: SqlAgentChatPane } = await import('./SqlAgentChatPane.vue')

    const rawMessage = '说明第一行\n说明第二行\n<b id="test-bold">加粗内容</b>'
    const html = await renderToString(
      Vue.createSSRApp(SqlAgentChatPane, {
        messages: [
          {
            id: 'asst-disc',
            role: 'assistant',
            content: rawMessage,
            timestamp: 1000,
            status: 'discussed',
            taskId: 'task-disc-9'
          }
        ],
        businessLogic: '',
        inputsList: [],
        outputsList: [],
        relationsList: [],
        requestJson: '',
        responseJson: '',
        isBusy: false,
        isCreating: false,
        cancelling: false,
        taskError: null,
        taskErrorCode: null,
        taskRequestId: null,
        clarificationAnswers: {},
        canSend: true,
        composerText: ''
      })
    )

    // Escaped HTML entities (no raw HTML tag rendered)
    expect(html).toMatch(/&lt;b id=(&quot;|")test-bold(&quot;|")&gt;加粗内容&lt;\/b&gt;/)
    expect(html).not.toContain('<b id="test-bold">')
    expect(html).toContain('说明第一行\n说明第二行')
  })

  it('empty state explains discussing first before confirming generation', async () => {
    const { renderToString } = await import('@vue/server-renderer')
    const { default: SqlAgentChatPane } = await import('./SqlAgentChatPane.vue')

    const html = await renderToString(
      Vue.createSSRApp(SqlAgentChatPane, {
        messages: [],
        businessLogic: '',
        inputsList: [],
        outputsList: [],
        relationsList: [],
        requestJson: '',
        responseJson: '',
        isBusy: false,
        isCreating: false,
        cancelling: false,
        taskError: null,
        taskErrorCode: null,
        taskRequestId: null,
        clarificationAnswers: {},
        canSend: true,
        composerText: ''
      })
    )

    expect(html).toContain('先讨论再确认生成')
  })
})
