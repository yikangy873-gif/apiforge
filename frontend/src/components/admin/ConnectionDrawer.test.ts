import { describe, expect, it, vi, beforeEach } from 'vitest'
import * as Vue from 'vue'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from '@vue/compiler-sfc'
import { transformSync } from 'esbuild'
import type { Connection } from '../../api/admin'

const mockTestModelConnection = vi.fn()
const mockTestDraftModelConnection = vi.fn()
const mockListModelConnections = vi.fn()

const descriptor = parse(readFileSync(new URL('./ConnectionDrawer.vue', import.meta.url), 'utf8')).descriptor
const script = compileScript(descriptor, { id: 'connection-drawer-test', genDefaultAs: 'component' })
const code = transformSync(script.content, { loader: 'ts', format: 'esm' }).code.replace(/^import[\s\S]*?from ["'][^"']+["'];?\n/gm, '')

const makeComponent = new Function(
  'context',
  `const {
    defineComponent, computed, ref, reactive, watch, nextTick, onUnmounted,
    testModelConnection, testDraftModelConnection, listModelConnections
  } = context;
  const _defineComponent = defineComponent;
  const X={}, CheckCircle2={}, AlertTriangle={}, AlertCircle={}, Loader2={}, Sliders={}, ChevronDown={}, ChevronUp={};
  ${code};
  return component;`
)

const ConnectionDrawerComponent = makeComponent({
  ...Vue,
  testModelConnection: (...args: any[]) => mockTestModelConnection(...args),
  testDraftModelConnection: (...args: any[]) => mockTestDraftModelConnection(...args),
  listModelConnections: (...args: any[]) => mockListModelConnections(...args),
})

const nullRenderer = Vue.createRenderer<any, any>({
  createElement: () => ({ children: [], attributes: {} }),
  createText: () => ({}),
  createComment: () => ({}),
  insert: () => {},
  remove: () => {},
  setText: () => {},
  setElementText: () => {},
  patchProp: () => {},
  parentNode: () => null,
  nextSibling: () => null,
})

const tick = async () => {
  for (let i = 0; i < 5; i++) {
    await Promise.resolve()
    await Vue.nextTick()
  }
}

describe('ConnectionDrawer 抽屉行为与基线管理', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('保存同ID模型后清空 apiKey 与 clearApiKey，并以服务端返回的 Connection 重建基线，消除 isConfigDirty', async () => {
    const initialConnection: Connection = {
      id: 'conn-1',
      name: 'DeepSeek Chat',
      protocol: 'chat_completions',
      baseUrl: 'https://api.deepseek.com',
      modelId: 'deepseek-chat',
      authMode: 'bearer',
      outputMode: 'json_schema',
      timeoutSec: 30,
      maxOutputTokens: 4096,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: true,
      connectionTest: 'passed',
      outputTest: 'passed',
      testedAt: '2026-10-16T00:00:00Z',
      version: 1,
    }

    const connectionProp = Vue.ref<Connection | null>(initialConnection)
    const openProp = Vue.ref(true)
    const saveSuccessVersionProp = Vue.ref<number | undefined>(undefined)
    let emittedSaveData: any = null
    let drawerExposed: any = null

    const HostComponent = Vue.defineComponent({
      setup() {
        return () =>
          Vue.h(ConnectionDrawerComponent, {
            open: openProp.value,
            connection: connectionProp.value,
            saveSuccessVersion: saveSuccessVersionProp.value,
            onSave: (data: any) => {
              emittedSaveData = data
            },
            ref: (el: any) => {
              drawerExposed = el
            },
          })
      },
    })

    const app = nullRenderer.createApp(HostComponent)
    app.mount({})
    await tick()

    expect(drawerExposed).toBeDefined()
    expect(drawerExposed.isConfigDirty).toBe(false)

    // 模拟用户在抽屉中输入新的 apiKey
    drawerExposed.form.apiKey = 'new-sk-12345'
    await tick()
    expect(drawerExposed.isConfigDirty).toBe(true)

    // 配置已改（新密钥）：先测试才能保存
    drawerExposed.handleSubmit()
    expect(emittedSaveData).toBeNull()
    mockTestDraftModelConnection.mockResolvedValue({ passed: true, message: 'ok', latencyMs: 5 })
    await drawerExposed.handleTestConnection()
    await drawerExposed.handleTestOutput()
    expect(drawerExposed.testsPassed).toBe(true)

    // 提交保存
    drawerExposed.handleSubmit()
    expect(emittedSaveData).toBeDefined()
    expect(emittedSaveData.apiKey).toBe('new-sk-12345')

    // 模拟服务端保存成功，父组件传入返回的最新 Connection（version 递增为 2，两项测试重置）
    const savedConnection: Connection = {
      ...initialConnection,
      version: 2,
      connectionTest: 'untested',
      outputTest: 'untested',
      testedAt: null,
    }
    connectionProp.value = savedConnection
    saveSuccessVersionProp.value = savedConnection.version
    await tick()

    // 关键契约校验：
    // 1. 瞬时密钥 form.apiKey 必须被清空
    expect(drawerExposed.form.apiKey).toBe('')
    expect(drawerExposed.form.clearApiKey).toBe(false)
    // 2. 基线基于服务端返回的 savedConnection 重建，不再 dirty，测试按钮恢复可用
    expect(drawerExposed.isConfigDirty).toBe(false)
    // 3. 版本号已对齐最新服务端数据
    expect(drawerExposed.form.version).toBe(2)

    app.unmount()
  })

  it('测试期间修改表单时，基线不能来自未保存的表单，保持 isConfigDirty 为 true 并禁止误标已测试', async () => {
    const connection: Connection = {
      id: 'conn-2',
      name: 'Claude 3.5 Sonnet',
      protocol: 'chat_completions',
      baseUrl: 'https://api.anthropic.com',
      modelId: 'claude-3-5',
      authMode: 'bearer',
      outputMode: 'json_schema',
      timeoutSec: 40,
      maxOutputTokens: 8192,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: true,
      connectionTest: 'untested',
      outputTest: 'untested',
      testedAt: null,
      version: 1,
    }

    const connectionProp = Vue.ref<Connection | null>(connection)
    const openProp = Vue.ref(true)
    let drawerExposed: any = null

    const HostComponent = Vue.defineComponent({
      setup() {
        return () =>
          Vue.h(ConnectionDrawerComponent, {
            open: openProp.value,
            connection: connectionProp.value,
            ref: (el: any) => {
              drawerExposed = el
            },
          })
      },
    })

    const app = nullRenderer.createApp(HostComponent)
    app.mount({})
    await tick()

    // 用户在表单中修改了 baseUrl（未保存）
    drawerExposed.form.baseUrl = 'https://api.modified.com'
    await tick()
    expect(drawerExposed.isConfigDirty).toBe(true)

    // 假设刷新或测试完成后下发服务端 connection
    const refreshedSameConn: Connection = {
      ...connection,
    }
    connectionProp.value = refreshedSameConn
    await tick()

    // 表单依然是修改过的，基线严格来自服务端而不是未保存的表单，因此依然保持 dirty
    expect(drawerExposed.isConfigDirty).toBe(true)
    expect(drawerExposed.canEnable).toBe(false)

    app.unmount()
  })

  it('保存成功更新到达时，不覆写用户在等待期间输入的新编辑', async () => {
    const initialConnection: Connection = {
      id: 'conn-3',
      name: 'Model 3',
      protocol: 'chat_completions',
      baseUrl: 'https://api.initial.com',
      modelId: 'model-3',
      authMode: 'bearer',
      outputMode: 'json_schema',
      timeoutSec: 30,
      maxOutputTokens: 4096,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: true,
      connectionTest: 'untested',
      outputTest: 'untested',
      testedAt: null,
      version: 1,
    }

    const connectionProp = Vue.ref<Connection | null>(initialConnection)
    const openProp = Vue.ref(true)
    let drawerExposed: any = null

    const HostComponent = Vue.defineComponent({
      setup() {
        return () =>
          Vue.h(ConnectionDrawerComponent, {
            open: openProp.value,
            connection: connectionProp.value,
            ref: (el: any) => {
              drawerExposed = el
            },
          })
      },
    })

    const app = nullRenderer.createApp(HostComponent)
    app.mount({})
    await tick()

    // 用户在保存中途继续编辑了 baseUrl 为新的地址
    drawerExposed.form.baseUrl = 'https://api.user-typed-new.com'
    await tick()

    // 服务端完成前一次保存返回
    const savedConnection: Connection = {
      ...initialConnection,
      baseUrl: 'https://api.initial.com',
      version: 2,
    }
    connectionProp.value = savedConnection
    await tick()

    // 关键校验：用户的最新编辑没有被旧保存结果覆盖，且由于与服务端基线不一致，正确保持 dirty 状态
    expect(drawerExposed.form.baseUrl).toBe('https://api.user-typed-new.com')
    expect(drawerExposed.isConfigDirty).toBe(true)

    app.unmount()
  })

  it('测试在飞行中时若模型切换，迟到的测试结果不覆写新模型状态', async () => {
    let resolveTest: any
    mockTestModelConnection.mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveTest = resolve
        })
    )

    const modelA: Connection = {
      id: 'conn-A',
      name: 'Model A',
      protocol: 'chat_completions',
      baseUrl: 'https://api.a.com',
      modelId: 'model-a',
      authMode: 'none',
      outputMode: 'text',
      timeoutSec: 10,
      maxOutputTokens: 1024,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: false,
      connectionTest: 'untested',
      outputTest: 'untested',
      testedAt: null,
      version: 1,
    }

    const connectionProp = Vue.ref<Connection | null>(modelA)
    const openProp = Vue.ref(true)
    let drawerExposed: any = null

    const HostComponent = Vue.defineComponent({
      setup() {
        return () =>
          Vue.h(ConnectionDrawerComponent, {
            open: openProp.value,
            connection: connectionProp.value,
            ref: (el: any) => {
              drawerExposed = el
            },
          })
      },
    })

    const app = nullRenderer.createApp(HostComponent)
    app.mount({})
    await tick()

    // 对 Model A 发起连接测试（处于等待中）
    drawerExposed.handleTestConnection()
    await tick()

    // 用户切换到 Model B
    const modelB: Connection = {
      id: 'conn-B',
      name: 'Model B',
      protocol: 'chat_completions',
      baseUrl: 'https://api.b.com',
      modelId: 'model-b',
      authMode: 'none',
      outputMode: 'text',
      timeoutSec: 20,
      maxOutputTokens: 2048,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: false,
      connectionTest: 'untested',
      outputTest: 'untested',
      testedAt: null,
      version: 1,
    }
    connectionProp.value = modelB
    await tick()

    expect(drawerExposed.form.id).toBe('conn-B')

    // Model A 迟到的测试返回了
    resolveTest({ passed: true, message: 'Model A 测试成功', latencyMs: 120 })
    await tick()

    // 校验：Model B 绝不会被 Model A 迟到的测试结果污染标记为已测试通过
    expect(drawerExposed.form.id).toBe('conn-B')
    expect(drawerExposed.canEnable).toBe(false)

    app.unmount()
  })

  it('测试开始后用户输入新密钥，测试完成刷新 Connection 时不丢弃新输入的密钥，仅在保存成功时清理', async () => {
    let resolveTest: any
    mockTestModelConnection.mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveTest = resolve
        })
    )
    mockListModelConnections.mockResolvedValue([])

    const model: Connection = {
      id: 'conn-test-key',
      name: 'Test Model',
      protocol: 'chat_completions',
      baseUrl: 'https://api.test.com',
      modelId: 'test-model',
      authMode: 'bearer',
      outputMode: 'json_schema',
      timeoutSec: 30,
      maxOutputTokens: 4096,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: true,
      connectionTest: 'untested',
      outputTest: 'untested',
      testedAt: null,
      version: 1,
    }

    const connectionProp = Vue.ref<Connection | null>(model)
    const openProp = Vue.ref(true)
    const saveSuccessVersionProp = Vue.ref<number | undefined>(undefined)
    let drawerExposed: any = null

    const HostComponent = Vue.defineComponent({
      setup() {
        return () =>
          Vue.h(ConnectionDrawerComponent, {
            open: openProp.value,
            connection: connectionProp.value,
            saveSuccessVersion: saveSuccessVersionProp.value,
            ref: (el: any) => {
              drawerExposed = el
            },
          })
      },
    })

    const app = nullRenderer.createApp(HostComponent)
    app.mount({})
    await tick()

    // 1. 发起连接测试
    drawerExposed.handleTestConnection()
    await tick()

    // 2. 测试在飞行中，用户在输入框输入新密钥
    drawerExposed.form.apiKey = 'new-typed-secret-key-xyz'
    await tick()
    expect(drawerExposed.form.apiKey).toBe('new-typed-secret-key-xyz')
    expect(drawerExposed.isConfigDirty).toBe(true)

    // 3. 测试完成并返回，服务端推送了刷新的 Connection（测试状态更新为 passed）
    resolveTest({ passed: true, message: '连通性测试通过', latencyMs: 80 })
    mockListModelConnections.mockResolvedValue([
      { ...model, connectionTest: 'passed' }
    ])
    await tick()

    const refreshedConn: Connection = {
      ...model,
      connectionTest: 'passed',
    }
    connectionProp.value = refreshedConn
    await tick()

    // 关键断言：Connection / 测试刷新绝不能冲掉用户刚刚输入的新密钥！
    expect(drawerExposed.form.apiKey).toBe('new-typed-secret-key-xyz')
    expect(drawerExposed.isConfigDirty).toBe(true)

    // 4. 用户提交并保存成功，saveSuccessVersion 更新
    saveSuccessVersionProp.value = 2
    connectionProp.value = {
      ...refreshedConn,
      version: 2,
    }
    await tick()

    // 保存成功后密钥才被安全清空
    expect(drawerExposed.form.apiKey).toBe('')
    expect(drawerExposed.isConfigDirty).toBe(false)

    app.unmount()
  })

  it('关闭重开同ID模型时：重置到服务端状态清空临时密钥，且迟到的旧测试结果被忽略不更新抽屉', async () => {
    let resolveOldTest: any
    mockTestModelConnection.mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveOldTest = resolve
        })
    )

    const model: Connection = {
      id: 'conn-same-id',
      name: 'Same ID Model',
      protocol: 'chat_completions',
      baseUrl: 'https://api.same.com',
      modelId: 'same-model',
      authMode: 'bearer',
      outputMode: 'json_schema',
      timeoutSec: 30,
      maxOutputTokens: 4096,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: true,
      connectionTest: 'untested',
      outputTest: 'untested',
      testedAt: null,
      version: 1,
    }

    const connectionProp = Vue.ref<Connection | null>(model)
    const openProp = Vue.ref(true)
    let drawerExposed: any = null
    const updatedEvents: Connection[] = []

    const HostComponent = Vue.defineComponent({
      setup() {
        return () =>
          Vue.h(ConnectionDrawerComponent, {
            open: openProp.value,
            connection: connectionProp.value,
            onUpdated: (conn: Connection) => {
              updatedEvents.push(conn)
            },
            ref: (el: any) => {
              drawerExposed = el
            },
          })
      },
    })

    const app = nullRenderer.createApp(HostComponent)
    app.mount({})
    await tick()

    // 1. 在干净未修改状态下启动测试（触发 mockTestModelConnection）
    drawerExposed.handleTestConnection()
    await tick()
    expect(mockTestModelConnection).toHaveBeenCalledWith('conn-same-id', 'connection')

    // 2. 测试飞行中，用户在抽屉中输入了临时未保存的 apiKey
    drawerExposed.form.apiKey = 'unsaved-temporary-key'
    await tick()
    expect(drawerExposed.form.apiKey).toBe('unsaved-temporary-key')

    // 3. 用户关闭抽屉
    openProp.value = false
    await tick()

    // 4. 用户重新打开同一个 ID 的模型
    openProp.value = true
    await tick()

    // 契约断言：重开同ID模型必须重置到服务端状态，清空旧临时密钥
    expect(drawerExposed.form.apiKey).toBe('')
    expect(drawerExposed.form.clearApiKey).toBe(false)
    expect(drawerExposed.isConfigDirty).toBe(false)

    // 5. 此时先前的旧测试 promise 迟到返回
    resolveOldTest({ passed: true, message: '旧测试通过', latencyMs: 50 })
    mockListModelConnections.mockResolvedValue([
      { ...model, connectionTest: 'passed' }
    ])
    await tick()

    // 契约断言：迟到的旧测试结果被 testSeq 和 activeEditingId 拦截，不更新当前抽屉状态，也不触发 onUpdated
    expect(updatedEvents.length).toBe(0)

    app.unmount()
  })
})

function mountDrawer(connection: Connection | null) {
  const connectionProp = Vue.ref<Connection | null>(connection)
  const state: { exposed: any; saved: any[] } = { exposed: null, saved: [] }
  const HostComponent = Vue.defineComponent({
    setup() {
      return () =>
        Vue.h(ConnectionDrawerComponent, {
          open: true,
          connection: connectionProp.value,
          onSave: (data: any) => { state.saved.push(data) },
          ref: (el: any) => { state.exposed = el },
        })
    },
  })
  const app = nullRenderer.createApp(HostComponent)
  app.mount({})
  return { app, state, connectionProp }
}

const enabledConnection: Connection = {
  id: 'conn-live',
  name: 'DeepSeek 本机验收',
  protocol: 'chat_completions',
  baseUrl: 'http://127.0.0.1:3065/v1',
  modelId: 'deepseek-v4.1-flash',
  authMode: 'bearer',
  outputMode: 'json_schema',
  timeoutSec: 45,
  maxOutputTokens: 8192,
  reasoningEffort: '',
  enabled: true,
  credentialConfigured: true,
  connectionTest: 'passed',
  outputTest: 'passed',
  testedAt: '2026-10-22T00:00:00Z',
  version: 3,
}

describe('ConnectionDrawer 先测试、后保存', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('启用中的连接换模型：未测试不能保存；草稿两项测试通过后可直接保存且保持启用', async () => {
    const { app, state } = mountDrawer(enabledConnection)
    await tick()
    const drawer = state.exposed
    expect(drawer.testsPassed).toBe(true)

    drawer.form.modelId = 'Qwen3.8-Flash'
    await tick()
    expect(drawer.needsTests).toBe(true)
    expect(drawer.connectionStatus).toBe('untested')
    drawer.handleSubmit()
    expect(state.saved).toHaveLength(0)

    mockTestDraftModelConnection.mockResolvedValue({ passed: true, message: '模型请求成功', latencyMs: 12 })
    await drawer.handleTestConnection()
    await drawer.handleTestOutput()
    expect(mockTestModelConnection).not.toHaveBeenCalled()
    expect(mockTestDraftModelConnection).toHaveBeenCalledTimes(2)
    const [sent, kind] = mockTestDraftModelConnection.mock.calls[0]
    expect(kind).toBe('connection')
    expect(sent.id).toBe('conn-live')
    expect(sent.modelId).toBe('Qwen3.8-Flash')
    expect(drawer.testsPassed).toBe(true)
    expect(drawer.canEnable).toBe(true)

    drawer.handleSubmit()
    expect(state.saved).toHaveLength(1)
    expect(state.saved[0].modelId).toBe('Qwen3.8-Flash')
    expect(state.saved[0].enabled).toBe(true)
    app.unmount()
  })

  it('测试通过后再改配置，结果作废，需重新测试', async () => {
    const { app, state } = mountDrawer(enabledConnection)
    await tick()
    const drawer = state.exposed
    drawer.form.modelId = 'Qwen3.8-Flash'
    mockTestDraftModelConnection.mockResolvedValue({ passed: true, message: 'ok', latencyMs: 1 })
    await drawer.handleTestConnection()
    await drawer.handleTestOutput()
    expect(drawer.testsPassed).toBe(true)

    drawer.form.modelId = 'Qwen3.8-Pro'
    await tick()
    expect(drawer.testsPassed).toBe(false)
    drawer.handleSubmit()
    expect(state.saved).toHaveLength(0)

    drawer.form.modelId = 'Qwen3.8-Flash'
    await tick()
    expect(drawer.testsPassed).toBe(true)
    app.unmount()
  })

  it('草稿测试失败时不能保存', async () => {
    const { app, state } = mountDrawer(enabledConnection)
    await tick()
    const drawer = state.exposed
    drawer.form.modelId = 'no-such-model'
    mockTestDraftModelConnection.mockResolvedValue({ passed: false, message: '模型不存在', latencyMs: 3 })
    await drawer.handleTestConnection()
    expect(drawer.connectionStatus).toBe('failed')
    drawer.handleSubmit()
    expect(state.saved).toHaveLength(0)
    app.unmount()
  })

  it('只改名称不需要重新测试', async () => {
    const { app, state } = mountDrawer(enabledConnection)
    await tick()
    const drawer = state.exposed
    drawer.form.name = '改个名字'
    await tick()
    expect(drawer.needsTests).toBe(false)
    drawer.handleSubmit()
    expect(state.saved).toHaveLength(1)
    app.unmount()
  })

  it('新建连接先在表单上测试，通过后才能保存', async () => {
    const { app, state } = mountDrawer(null)
    await tick()
    const drawer = state.exposed
    Object.assign(drawer.form, { name: '新模型', baseUrl: 'http://127.0.0.1:3065/v1', modelId: 'Qwen3.8-Flash', apiKey: 'sk-new' })
    await tick()
    drawer.handleSubmit()
    expect(state.saved).toHaveLength(0)

    mockTestDraftModelConnection.mockResolvedValue({ passed: true, message: 'ok', latencyMs: 1 })
    await drawer.handleTestConnection()
    await drawer.handleTestOutput()
    expect(mockTestDraftModelConnection.mock.calls[0][0].id).toBeUndefined()
    expect(mockTestDraftModelConnection.mock.calls[0][0].apiKey).toBe('sk-new')
    drawer.handleSubmit()
    expect(state.saved).toHaveLength(1)
    app.unmount()
  })
})
