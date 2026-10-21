import { describe, it, expect } from 'vitest'
import * as Vue from 'vue'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from '@vue/compiler-sfc'
import { transformSync } from 'esbuild'
import ResponseConfigPanel from './ResponseConfigPanel.vue'
import { groovyEntryTemplate, groovyGuideTemplate, requestScript } from '../../groovyExecution'
import { DEFAULT_GROOVY_RESPONSE_SCRIPT, GROOVY_EXAMPLES, getGroovySpecMarkdown } from '../../scriptResponse'

async function render(props = {}) {
  return renderToString(createSSRApp(ResponseConfigPanel, props))
}

const descriptor = parse(readFileSync(new URL('./ResponseConfigPanel.vue', import.meta.url), 'utf8')).descriptor
const script = compileScript(descriptor, { id: 'response-config-panel-test', genDefaultAs: 'component' })
const code = transformSync(script.content, { loader: 'ts', format: 'esm' }).code.replace(/^import[\s\S]*?from ["'][^"']+["'];?\n/gm, '')
const makeComponent = new Function(
  'context',
  `const { defineComponent, computed, ref, watch, onMounted, onBeforeUnmount, nextTick, groovyEntryTemplate, groovyGuideTemplate, requestScript, getGroovySpecMarkdown } = context;
   const _defineComponent = defineComponent;
   const RotateCcw={}, Code2={}, BookOpen={}, X={}, Copy={}, Check={}, AlertCircle={}, CodeEditor={};
   const DEFAULT_GROOVY_RESPONSE_SCRIPT = ${JSON.stringify(DEFAULT_GROOVY_RESPONSE_SCRIPT)};
   const GROOVY_EXAMPLES = ${JSON.stringify(GROOVY_EXAMPLES)};
   let mockCopyResult = true;
   const copyText = async (text) => mockCopyResult;
   ${code};
   return { component, setMockCopyResult: (val) => { mockCopyResult = val; } };`
)
const { component, setMockCopyResult } = makeComponent({ ...Vue, groovyEntryTemplate, groovyGuideTemplate, requestScript, getGroovySpecMarkdown })

describe('ResponseConfigPanel UI & Contract (SSR)', () => {
  it('shows the class entry and JDBC contract in execution-only mode', async () => {
    const html = await render({ executionOnly: true, method: 'GET' })
    expect(html).toContain('Groovy 业务脚本')
    expect(html).toContain('填入类入口模板')
    expect(html).toContain('invoke(Map params, String currentEnv)')
    expect(html).toContain('完整 Body（GET 为 Query）')
    expect(html).not.toContain('rows 是 SQL 查询结果数组')
    expect(html).toContain('序列和外部 HTTP 副作用无法回滚')
  })
  it('renders Groovy script editor directly and removes old envelope / strategy UI', async () => {
    const html = await render()
    // Should show Groovy editor elements
    expect(html).toContain('Groovy 转换脚本')
    expect(html).toContain('受限子集')
    expect(html).toContain('GROOVY 规范')
    expect(html).toContain('填入默认脚本')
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
      responseScript: '',
      initialSpecModalOpen: false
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
      responseScript: 'return [count: rows.size()]',
      initialSpecModalOpen: false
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
      responseScript: '',
      initialSpecModalOpen: false
    })

    let exposedState: any = {}
    const instance = component.setup(props, {
      emit,
      expose: (exp: any) => { exposedState = exp },
      slots: {},
      attrs: {}
    })
    const methods = { ...instance, ...exposedState }

    // 1. Initial template insert action -> 直接调用真实 handleInsertDefaultScript
    methods.handleInsertDefaultScript()
    expect(emitted).toEqual([
      { event: 'update:responseTemplate', payload: '' },
      { event: 'update:responseShape', payload: 'array' },
      { event: 'update:responseEncoding', payload: 'structured' },
      { event: 'update:responseScript', payload: 'return rows.singleOrNull()' }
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

  it('inserts full guide template on class entry action and simple starter template on default script action in execution-only mode', async () => {
    const emitted: { event: string; payload?: any }[] = []
    const emit = (event: string, payload?: any) => emitted.push({ event, payload })

    const props = Vue.reactive({
      responseShape: 'array' as const,
      responseEncoding: 'structured' as const,
      responseTemplate: '',
      responseScript: '',
      executionOnly: true,
      method: 'POST',
      initialSpecModalOpen: false
    })

    let exposedState: any = {}
    const instance = component.setup(props, {
      emit,
      expose: (exp: any) => { exposedState = exp },
      slots: {},
      attrs: {}
    })
    const methods = { ...instance, ...exposedState }

    // 1. Template button logic calls updateScript(groovyGuideTemplate)
    expect(descriptor.template?.content).toContain('@click="updateScript(groovyGuideTemplate)"')
    methods.updateScript(groovyGuideTemplate)
    expect(emitted).toEqual([
      { event: 'update:responseTemplate', payload: '' },
      { event: 'update:responseShape', payload: 'array' },
      { event: 'update:responseEncoding', payload: 'structured' },
      { event: 'update:responseScript', payload: groovyGuideTemplate }
    ])

    // 2. Default script button calls handleInsertDefaultScript, emitting requestScript('POST')
    emitted.length = 0
    methods.handleInsertDefaultScript()
    expect(emitted).toEqual([
      { event: 'update:responseTemplate', payload: '' },
      { event: 'update:responseShape', payload: 'array' },
      { event: 'update:responseEncoding', payload: 'structured' },
      { event: 'update:responseScript', payload: requestScript('POST') }
    ])

    expect(groovyGuideTemplate).not.toBe(groovyEntryTemplate)
  })
})

describe('ResponseConfigPanel GROOVY Specification Dialog Interaction & Immutability', () => {
  it('opens and closes modal, and copies examples without modifying the draft (0 emits)', async () => {
    const emitted: { event: string; payload?: any }[] = []
    const emit = (event: string, payload?: any) => emitted.push({ event, payload })

    const props = Vue.reactive({
      responseShape: 'array' as const,
      responseEncoding: 'structured' as const,
      responseTemplate: '',
      responseScript: 'return rows.singleOrNull()',
      initialSpecModalOpen: false
    })

    let exposedState: any = {}
    const instance = component.setup(props, {
      emit,
      expose: (exp: any) => { exposedState = exp },
      slots: {},
      attrs: {}
    })
    const methods = { ...instance, ...exposedState }

    expect(methods.specModalOpen.value).toBe(false)

    // Open modal
    methods.openSpecModal()
    expect(methods.specModalOpen.value).toBe(true)

    // Copy example 1 successfully
    setMockCopyResult(true)
    await methods.copyExampleCode('return rows.singleOrNull()', 'single-or-null')

    // Copy example 5 with copy failure simulation
    setMockCopyResult(false)
    await methods.copyExampleCode('return [code: 200, data: rows]', 'custom-envelope')

    // Close modal
    methods.closeSpecModal()
    expect(methods.specModalOpen.value).toBe(false)

    // Critical assertion: none of opening, closing, or copying should emit any draft updates!
    expect(emitted).toHaveLength(0)
  })

  it('renders modal content when open, checking required instructions, 5 examples, syntax, and quota', async () => {
    const html = await render({
      responseScript: 'return rows.singleOrNull()',
      initialSpecModalOpen: true
    })

    // 1. Chinese editing instruction verification (需求 3)
    expect(html).toContain('输入变量：')
    expect(html).toContain('rows')
    expect(html).toContain('PostgreSQL 驼峰别名必须用双引号包裹')
    expect(html).toContain('AS &quot;staffName&quot;')
    expect(html).toContain('平台不会自动包裹')
    expect(html).toContain('0 条返回')
    expect(html).toContain('1 条返回对象，多条直接报错（需收紧 WHERE 条件或改用数组）')
    expect(html).toContain('从请求、SQL 或外部接口读取并组装')
    expect(html).toContain('手工修改仅改变当前界面草稿，修改脚本会使原测试证明失效')
    expect(html).toContain('测试工作台')

    // 2. 5 examples verification (需求 4)
    expect(html).toContain('return rows.singleOrNull()')
    expect(html).toContain('return rows')
    expect(html).toContain('无数据为 []')
    expect(html).toContain("def row = rows.singleOrNull(); return row == null ? null : [staffName: row[&#39;staffName&#39;], staffId: row[&#39;staffId&#39;]]")
    expect(html).toContain("return rows.collect { [staffName: it[&#39;staffName&#39;], staffId: it[&#39;staffId&#39;]] }")
    expect(html).toContain('return [code: 200, data: rows]')
    expect(html).toContain('复制')

    // 3. Supported and Unsupported Syntax verification (需求 5)
    expect(html).toContain('明确支持语法')
    expect(html).toContain('def')
    expect(html).toContain('return')
    expect(html).toContain('if')
    expect(html).toContain('Map / List 字面量')
    expect(html).toContain('groupBy')
    expect(html).toContain('collect')
    expect(html).toContain('findAll')
    expect(html).toContain('unique')
    expect(html).toContain('singleOrNull()')
    expect(html).toContain('不开放任意 Java API')
    expect(html).toContain('循环')
    expect(html).toContain('request')
    expect(html).toContain('NamedParameterJdbcTemplate')

    // 4. Resource quota & limitations verification (需求 5)
    expect(html).toContain('16 KiB')
    expect(html).toContain('4000')
    expect(html).toContain('200,000 步')
    expect(html).toContain('500 ms')
    expect(html).toContain('10,000 行')
    expect(html).toContain('16 层')
    expect(html).toContain('输入与输出各≤256KiB')

    // 5. Markdown specification and copy button verification
    expect(html).toContain('图文排版')
    expect(html).toContain('Markdown 规范')
    expect(html).toContain('复制 Markdown 规范')
  })

  it('supports copying full markdown specification and switching to markdown view', async () => {
    const emitted: { event: string; payload?: any }[] = []
    const emit = (event: string, payload?: any) => emitted.push({ event, payload })

    const props = Vue.reactive({
      responseShape: 'array' as const,
      responseEncoding: 'structured' as const,
      responseTemplate: '',
      responseScript: 'return rows.singleOrNull()',
      initialSpecModalOpen: true,
      executionOnly: true
    })

    let exposedState: any = {}
    const instance = component.setup(props, {
      emit,
      expose: (exp: any) => { exposedState = exp },
      slots: {},
      attrs: {}
    })
    const methods = { ...instance, ...exposedState }

    // Initial view mode is rich
    expect(methods.specViewMode.value).toBe('rich')

    // Markdown text exists and contains essential sections
    const md = methods.markdownSpecText.value
    expect(md).toContain('# GROOVY 脚本规范（受限执行环境）')
    expect(md).toContain('## 1. 编辑与输出说明')
    expect(md).toContain('## 2. 业务脚本结构与受限 API')
    expect(md).toContain('OrchestrationContextUtil')
    expect(md).toContain('NamedParameterJdbcTemplate')
    expect(md).toContain('## 3. 常用脚本示例')
    expect(md).toContain('## 4. 语法支持与安全限制')
    expect(md).toContain('## 5. 配额与运行预算')

    // Copy full markdown
    setMockCopyResult(true)
    await methods.copyFullMarkdown()
    expect(methods.mdCopyStatus.value).toBe('success')

    // Copy restricted imports code in rich view
    await methods.copyExampleCode(methods.RESTRICTED_IMPORTS_CODE, 'restricted-imports')
    expect(methods.copyStatusMap.value['restricted-imports']).toBe('success')

    // Switch to markdown view mode
    methods.specViewMode.value = 'markdown'
    expect(methods.specViewMode.value).toBe('markdown')

    // Copy action and switching view do NOT emit any draft mutations
    expect(emitted).toHaveLength(0)
  })
})
