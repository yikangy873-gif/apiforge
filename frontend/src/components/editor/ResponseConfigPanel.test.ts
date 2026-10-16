import { describe, it, expect } from 'vitest'
import * as Vue from 'vue'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from '@vue/compiler-sfc'
import { transformSync } from 'esbuild'
import ResponseConfigPanel from './ResponseConfigPanel.vue'

async function render(props = {}) {
  return renderToString(createSSRApp(ResponseConfigPanel, props))
}

const descriptor = parse(readFileSync(new URL('./ResponseConfigPanel.vue', import.meta.url), 'utf8')).descriptor
const script = compileScript(descriptor, { id: 'response-config-panel-test', genDefaultAs: 'component' })
const code = transformSync(script.content, { loader: 'ts', format: 'esm' }).code.replace(/^import[\s\S]*?from ["'][^"']+["'];?\n/gm, '')
const makeComponent = new Function(
  'context',
  `const { defineComponent, computed, ref, watch } = context;
   const _defineComponent = defineComponent;
   const RotateCcw={}, Code2={}, CodeEditor={};
   ${code};
   return component;`
)
const component = makeComponent({ ...Vue })

describe('ResponseConfigPanel UI & Contract (SSR)', () => {
  it('renders Groovy script editor directly and removes old envelope / strategy UI', async () => {
    const html = await render()
    // Should show Groovy editor elements
    expect(html).toContain('Groovy 转换脚本')
    expect(html).toContain('受限子集')
    expect(html).toContain('填入初始模板')
    expect(html).toContain('清空脚本')
    expect(html).toContain('rows 是 SQL 查询结果数组')

    // Should NOT contain old shell elements or legacy migration banner
    expect(html).not.toContain('响应包装策略')
    expect(html).not.toContain('响应外壳')
    expect(html).not.toContain('结果集数据外形与编码')
    expect(html).not.toContain('业务状态码与提示语映射')
    expect(html).not.toContain('响应结构示例')
    expect(html).not.toContain('未执行 SQL')
    expect(html).not.toContain('清空并切回外壳')
    expect(html).not.toContain('当前沿用已有返回配置')
  })

  it('renders succinct generalized hint when no script is configured', async () => {
    const htmlNoScript = await render({
      responseShape: 'array',
      responseEncoding: 'structured',
      responseTemplate: '',
      responseScript: ''
    })
    expect(htmlNoScript).toContain('未配置脚本时：直接返回查询结果；配置后以脚本')
    expect(htmlNoScript).toContain('return')
    expect(htmlNoScript).toContain('为完整响应')
    expect(htmlNoScript).not.toContain('直接返回结构化对象数组（array')
  })

  it('displays script execution output description when script is provided', async () => {
    const htmlWithScript = await render({
      responseShape: 'array',
      responseEncoding: 'structured',
      responseTemplate: '',
      responseScript: 'return [data: rows]'
    })
    expect(htmlWithScript).toContain('脚本输出：')
    expect(htmlWithScript).toContain('return [data: rows]')
    expect(htmlWithScript).not.toContain('未配置脚本时：直接返回查询结果')
  })
})

describe('ResponseConfigPanel Lifecycle & Event Emits', () => {
  it('does NOT emit any events on mount or prop updates with empty config', async () => {
    const emitted: { event: string; payload?: any }[] = []
    const emit = (event: string, payload?: any) => emitted.push({ event, payload })
    const props = Vue.reactive({
      responseShape: 'array' as const,
      responseEncoding: 'structured' as const,
      responseTemplate: '',
      responseScript: ''
    })

    component.setup(props, { emit, expose: () => {}, slots: {}, attrs: {} })

    // Mount must not emit
    expect(emitted).toHaveLength(0)

    // Updating prop must not emit
    props.responseTemplate = ''
    await Vue.nextTick()
    expect(emitted).toHaveLength(0)
  })

  it('does NOT emit any events on mount when existing script is provided', async () => {
    const emitted: { event: string; payload?: any }[] = []
    const emit = (event: string, payload?: any) => emitted.push({ event, payload })
    const props = Vue.reactive({
      responseShape: 'array' as const,
      responseEncoding: 'structured' as const,
      responseTemplate: '',
      responseScript: 'return [count: rows.size()]'
    })

    component.setup(props, { emit, expose: () => {}, slots: {}, attrs: {} })

    expect(emitted).toHaveLength(0)
  })

  it('explicitly editing or clearing script emits all four fields and normalizes config', async () => {
    const emitted: { event: string; payload?: any }[] = []
    const emit = (event: string, payload?: any) => emitted.push({ event, payload })

    const props = Vue.reactive({
      responseShape: 'array' as const,
      responseEncoding: 'structured' as const,
      responseTemplate: '',
      responseScript: ''
    })

    let exposedState: any = {}
    const instance = component.setup(props, {
      emit,
      expose: (exp: any) => { exposedState = exp },
      slots: {},
      attrs: {}
    })
    const methods = { ...instance, ...exposedState }

    // 1. Initial template insert action
    methods.handleInsertTemplate()
    expect(emitted).toEqual([
      { event: 'update:responseTemplate', payload: '' },
      { event: 'update:responseShape', payload: 'array' },
      { event: 'update:responseEncoding', payload: 'structured' },
      { event: 'update:responseScript', payload: 'return [data: rows]' }
    ])

    // 2. Clear script action - must NOT revive shell, emits empty script and structured array defaults
    emitted.length = 0
    methods.handleClearScript()
    expect(emitted).toEqual([
      { event: 'update:responseTemplate', payload: '' },
      { event: 'update:responseShape', payload: 'array' },
      { event: 'update:responseEncoding', payload: 'structured' },
      { event: 'update:responseScript', payload: '' }
    ])

    // 3. User typing in editor (updateScript handler)
    emitted.length = 0
    methods.updateScript('def r = rows; return r')
    expect(emitted).toEqual([
      { event: 'update:responseTemplate', payload: '' },
      { event: 'update:responseShape', payload: 'array' },
      { event: 'update:responseEncoding', payload: 'structured' },
      { event: 'update:responseScript', payload: 'def r = rows; return r' }
    ])
  })
})
