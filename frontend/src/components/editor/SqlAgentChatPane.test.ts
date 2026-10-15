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
})
