import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ConnectionDrawer from '@/components/connections/ConnectionDrawer.vue'
import ModelServicesView from '@/views/ModelServicesView.vue'
import type { Connection } from '@/types/connection'
import * as connApi from '@/api/connections'

const mockPush = vi.fn()
vi.mock('vue-router', () => ({
  useRouter: () => ({
    push: mockPush
  })
}))

const baseConnection: Connection = {
  id: 'conn-1',
  name: '公司内网模型',
  protocol: 'chat_completions',
  baseUrl: 'https://models.example.internal/v1',
  modelId: 'company-sql-model',
  authMode: 'bearer',
  outputMode: 'json_schema',
  timeoutSec: 45,
  maxOutputTokens: 8192,
  reasoningEffort: '',
  enabled: false,
  credentialConfigured: true,
  connectionTest: 'untested',
  outputTest: 'untested',
  testedAt: null,
  version: 1
}

describe('Model Connection & Drawer Behavior', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    mockPush.mockReset()
  })

  it('never echoes stored API key, displays "已配置" badge, and supports clearApiKey', async () => {
    const wrapper = mount(ConnectionDrawer, {
      props: {
        open: true,
        connection: { ...baseConnection, credentialConfigured: true }
      }
    })

    // Input must be blank
    const apiKeyInput = wrapper.find('input#conn-api-key')
    expect((apiKeyInput.element as HTMLInputElement).value).toBe('')
    expect(wrapper.text()).toContain('已配置')

    // Check clearApiKey
    const clearCheckbox = wrapper.find('.clear-key-option input[type="checkbox"]')
    expect(clearCheckbox.exists()).toBe(true)
    await clearCheckbox.setValue(true)

    // Trigger save
    await wrapper.find('form.drawer-body').trigger('submit.prevent')

    expect(wrapper.emitted('save')).toBeTruthy()
    const savedPayload = wrapper.emitted('save')![0][0] as any
    expect(savedPayload.clearApiKey).toBe(true)
    expect(savedPayload.apiKey).toBeUndefined()
  })

  it('prevents testing when configuration has unsaved changes', async () => {
    const wrapper = mount(ConnectionDrawer, {
      props: {
        open: true,
        connection: { ...baseConnection, id: 'conn-1' }
      }
    })

    // Initially, connection has id and is not dirty, test buttons enabled
    const testBtns = wrapper.findAll('.test-row button')
    expect(testBtns[0].attributes('disabled')).toBeUndefined()

    // Modify a field (e.g. baseUrl)
    const baseUrlInput = wrapper.find('input#conn-base-url')
    await baseUrlInput.setValue('https://models.example.internal/v2')

    // Now dirty! Test buttons must be disabled and warning shown
    expect(wrapper.text()).toContain('检测到当前表单配置有修改，请先保存配置后再测试已保存的连接')
    const updatedTestBtns = wrapper.findAll('.test-row button')
    expect(updatedTestBtns[0].attributes('disabled')).toBeDefined()
    expect(updatedTestBtns[1].attributes('disabled')).toBeDefined()
  })

  it('strictly forbids enabling unless BOTH connection and output tests pass', async () => {
    // Case 1: untested / untested -> disabled
    const wrapper1 = mount(ConnectionDrawer, {
      props: {
        open: true,
        connection: {
          ...baseConnection,
          connectionTest: 'untested',
          outputTest: 'untested'
        }
      }
    })
    const switchInput1 = wrapper1.find('.switch input[type="checkbox"]')
    expect(switchInput1.attributes('disabled')).toBeDefined()
    expect(wrapper1.text()).toContain('需服务连接与结构化输出两项测试均通过后方可启用')

    // Case 2: passed / failed -> disabled
    const wrapper2 = mount(ConnectionDrawer, {
      props: {
        open: true,
        connection: {
          ...baseConnection,
          connectionTest: 'passed',
          outputTest: 'failed'
        }
      }
    })
    const switchInput2 = wrapper2.find('.switch input[type="checkbox"]')
    expect(switchInput2.attributes('disabled')).toBeDefined()

    // Case 3: passed / passed -> can enable!
    const wrapper3 = mount(ConnectionDrawer, {
      props: {
        open: true,
        connection: {
          ...baseConnection,
          connectionTest: 'passed',
          outputTest: 'passed'
        }
      }
    })
    const switchInput3 = wrapper3.find('.switch input[type="checkbox"]')
    expect(switchInput3.attributes('disabled')).toBeUndefined()
    expect(wrapper3.text()).toContain('双项测试已通过，可随时启用或停用')
  })

  it('shows real empty state when no model connections exist', async () => {
    vi.spyOn(connApi, 'listConnections').mockResolvedValue([])

    const wrapper = mount(ModelServicesView)
    await wrapper.vm.$nextTick()
    await wrapper.vm.$nextTick()

    expect(wrapper.text()).toContain('暂无模型连接')
    expect(wrapper.find('table.data-table').exists()).toBe(false)
  })

  it('preserves test message and latency when version increments from server sync', async () => {
    vi.spyOn(connApi, 'testConnection').mockResolvedValue({
      passed: true,
      message: 'HTTP 200 OK - 模型连接成功',
      latencyMs: 128
    })
    vi.spyOn(connApi, 'listConnections').mockResolvedValue([
      {
        ...baseConnection,
        version: 2,
        connectionTest: 'passed'
      }
    ])

    const wrapper = mount(ConnectionDrawer, {
      props: {
        open: true,
        connection: baseConnection
      }
    })

    const testBtn = wrapper.findAll('.test-row button')[0]
    await testBtn.trigger('click')
    await wrapper.vm.$nextTick()
    await new Promise((resolve) => setTimeout(resolve, 10))

    expect(wrapper.emitted('updated')).toBeTruthy()

    // Now parent updates connection prop with new version
    await wrapper.setProps({
      connection: {
        ...baseConnection,
        version: 2,
        connectionTest: 'passed'
      }
    })
    await wrapper.vm.$nextTick()

    // Message and latency must still be displayed!
    expect(wrapper.text()).toContain('HTTP 200 OK - 模型连接成功')
    expect(wrapper.text()).toContain('128ms')
  })

  it('clears apiKey and enables test buttons after successful save of existing connection key', async () => {
    const wrapper = mount(ConnectionDrawer, {
      props: {
        open: true,
        connection: { ...baseConnection, credentialConfigured: true, version: 1 }
      }
    })

    const apiKeyInput = wrapper.find('input#conn-api-key')
    expect((apiKeyInput.element as HTMLInputElement).value).toBe('')

    // Modify key
    await apiKeyInput.setValue('qa-replaced-provider-key')
    expect((apiKeyInput.element as HTMLInputElement).value).toBe('qa-replaced-provider-key')

    // Test buttons must be disabled because config is dirty
    const testBtns = wrapper.findAll('.test-row button')
    expect(testBtns[0].attributes('disabled')).toBeDefined()
    expect(testBtns[1].attributes('disabled')).toBeDefined()

    // Submit save
    await wrapper.find('form.drawer-body').trigger('submit.prevent')
    expect(wrapper.emitted('save')).toBeTruthy()
    const payload = wrapper.emitted('save')![0][0] as any
    expect(payload.apiKey).toBe('qa-replaced-provider-key')

    // Simulate parent save success receipt
    await wrapper.setProps({
      saveReceiptToken: 1,
      saveSuccessMsg: '配置已保存。请完成两项测试后再开启启用。',
      connection: {
        ...baseConnection,
        credentialConfigured: true,
        version: 2,
        connectionTest: 'untested',
        outputTest: 'untested'
      }
    })
    await wrapper.vm.$nextTick()

    // API Key input must now be empty
    expect((wrapper.find('input#conn-api-key').element as HTMLInputElement).value).toBe('')
    // Test buttons must be enabled (testable!)
    const updatedTestBtns = wrapper.findAll('.test-row button')
    expect(updatedTestBtns[0].attributes('disabled')).toBeUndefined()
    expect(updatedTestBtns[1].attributes('disabled')).toBeUndefined()
  })

  it('resets clearApiKey on success and preserves user input on failure', async () => {
    const wrapper = mount(ConnectionDrawer, {
      props: {
        open: true,
        connection: { ...baseConnection, credentialConfigured: true, version: 1 }
      }
    })

    // 1) Test failure: user inputs new key and save fails
    const apiKeyInput = wrapper.find('input#conn-api-key')
    await apiKeyInput.setValue('my-pending-key')
    await wrapper.find('form.drawer-body').trigger('submit.prevent')

    // Parent reports error
    await wrapper.setProps({
      saveError: new Error('网络错误，保存失败')
    })
    await wrapper.vm.$nextTick()

    // Key must NOT be cleared, user input preserved
    expect((wrapper.find('input#conn-api-key').element as HTMLInputElement).value).toBe('my-pending-key')
    expect(wrapper.text()).toContain('网络错误，保存失败')

    // 2) Check clearApiKey and simulate save failure
    const clearCheckbox = wrapper.find('.clear-key-option input[type="checkbox"]')
    await clearCheckbox.setValue(true)
    await wrapper.find('form.drawer-body').trigger('submit.prevent')
    await wrapper.setProps({
      saveError: new Error('权限冲突')
    })
    await wrapper.vm.$nextTick()
    expect((clearCheckbox.element as HTMLInputElement).checked).toBe(true)

    // 3) Now simulate successful save of clearApiKey
    await wrapper.setProps({
      saveError: undefined,
      saveReceiptToken: 1,
      saveSuccessMsg: '配置已保存',
      connection: {
        ...baseConnection,
        credentialConfigured: false,
        version: 2
      }
    })
    await wrapper.vm.$nextTick()

    // clearApiKey must be reset, dirty state cleared
    expect(wrapper.find('.clear-key-option input[type="checkbox"]').exists()).toBe(false)
    const testBtns = wrapper.findAll('.test-row button')
    expect(testBtns[0].attributes('disabled')).toBeUndefined()
  })
})
