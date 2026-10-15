import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import AgentSettingsView from '@/views/AgentSettingsView.vue'
import * as agentApi from '@/api/agents'
import * as clientApi from '@/api/clients'
import * as connApi from '@/api/connections'
import type { Client } from '@/types/client'
import type { Connection } from '@/types/connection'

describe('Agent Settings & Client/Tenant Scoped Binding', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  const sampleClients: Client[] = [
    {
      id: 'client-prod',
      name: '生产环境接口平台',
      tenantIds: ['tenant-finance', 'tenant-ops'],
      modelProfileIds: ['conn-qualified', 'conn-untested'],
      enabled: true,
      maxConcurrent: 2,
      agentIds: ['sql-interface'],
      version: 1,
      createdAt: '2026-10-15T00:00:00Z'
    }
  ]

  const sampleConnections: Connection[] = [
    // 1. Qualified model: authorized in client, enabled, both tests passed
    {
      id: 'conn-qualified',
      name: '合格模型-通义千问',
      protocol: 'chat_completions',
      baseUrl: 'https://models.example/v1',
      modelId: 'qwen-max',
      authMode: 'bearer',
      outputMode: 'json_schema',
      timeoutSec: 45,
      maxOutputTokens: 8192,
      reasoningEffort: '',
      enabled: true,
      credentialConfigured: true,
      connectionTest: 'passed',
      outputTest: 'passed',
      testedAt: '2026-10-15T01:00:00Z',
      version: 1
    },
    // 2. Untested model: authorized in client, but untested
    {
      id: 'conn-untested',
      name: '未测试模型',
      protocol: 'chat_completions',
      baseUrl: 'https://models.example/v1',
      modelId: 'untested-model',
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
    },
    // 3. Tested passed, but NOT authorized in client
    {
      id: 'conn-unauthorized',
      name: '未授权模型',
      protocol: 'chat_completions',
      baseUrl: 'https://models.example/v1',
      modelId: 'secret-model',
      authMode: 'bearer',
      outputMode: 'json_schema',
      timeoutSec: 45,
      maxOutputTokens: 8192,
      reasoningEffort: '',
      enabled: true,
      credentialConfigured: true,
      connectionTest: 'passed',
      outputTest: 'passed',
      testedAt: '2026-10-15T01:00:00Z',
      version: 1
    }
  ]

  it('filters available models strictly to authorized, enabled, and dual-tested connections', async () => {
    vi.spyOn(agentApi, 'listAgents').mockResolvedValue([
      { id: 'sql-interface', name: 'SQL 接口 Agent', available: true, contractVersion: 'sql.generate.v1' }
    ])
    vi.spyOn(agentApi, 'getSqlAgentSettings').mockResolvedValue([])
    vi.spyOn(clientApi, 'listClients').mockResolvedValue(sampleClients)
    vi.spyOn(connApi, 'listConnections').mockResolvedValue(sampleConnections)

    const wrapper = mount(AgentSettingsView)
    await flushPromises()

    // 1. Select Client
    const clientSelect = wrapper.find('select#setting-client')
    await clientSelect.setValue('client-prod')
    await flushPromises()

    // 2. Tenant select should now contain tenant-finance and tenant-ops
    const tenantSelect = wrapper.find('select#setting-tenant')
    const tenantOptions = tenantSelect.findAll('option')
    const tenantValues = tenantOptions.map((o) => o.attributes('value'))
    expect(tenantValues).toContain('tenant-finance')
    expect(tenantValues).toContain('tenant-ops')

    await tenantSelect.setValue('tenant-finance')
    await flushPromises()

    // 3. Candidate models should ONLY contain 'conn-qualified'
    // 'conn-untested' is excluded because enabled is false & tests are untested
    // 'conn-unauthorized' is excluded because it's not in client.modelProfileIds
    const modelSelect = wrapper.find('select#setting-model')
    const modelOptions = modelSelect.findAll('option')
    const modelValues = modelOptions.map((o) => o.attributes('value'))

    expect(modelValues).toContain('conn-qualified')
    expect(modelValues).not.toContain('conn-untested')
    expect(modelValues).not.toContain('conn-unauthorized')
  })

  it('saves setting with version when user submits valid client, tenant, and model', async () => {
    vi.spyOn(agentApi, 'listAgents').mockResolvedValue([])
    vi.spyOn(agentApi, 'getSqlAgentSettings').mockResolvedValue([])
    vi.spyOn(clientApi, 'listClients').mockResolvedValue(sampleClients)
    vi.spyOn(connApi, 'listConnections').mockResolvedValue(sampleConnections)

    const saveSpy = vi.spyOn(agentApi, 'saveSqlAgentSetting').mockResolvedValue({
      clientId: 'client-prod',
      tenantId: 'tenant-finance',
      modelProfileId: 'conn-qualified',
      enabled: true,
      version: 1
    })

    const wrapper = mount(AgentSettingsView)
    await flushPromises()

    await wrapper.find('select#setting-client').setValue('client-prod')
    await flushPromises()
    await wrapper.find('select#setting-tenant').setValue('tenant-finance')
    await flushPromises()
    await wrapper.find('select#setting-model').setValue('conn-qualified')

    await wrapper.find('form.setting-form').trigger('submit.prevent')

    expect(saveSpy).toHaveBeenCalledWith({
      clientId: 'client-prod',
      tenantId: 'tenant-finance',
      modelProfileId: 'conn-qualified',
      enabled: true,
      version: 0
    })
  })

  it('prohibits activation and shows clear unavailable status for Vue Agent', async () => {
    vi.spyOn(agentApi, 'listAgents').mockResolvedValue([])
    vi.spyOn(agentApi, 'getSqlAgentSettings').mockResolvedValue([])
    vi.spyOn(clientApi, 'listClients').mockResolvedValue([])
    vi.spyOn(connApi, 'listConnections').mockResolvedValue([])

    const wrapper = mount(AgentSettingsView)
    await flushPromises()

    expect(wrapper.text()).toContain('灵页 Vue Agent')
    expect(wrapper.text()).toContain('未接入')
    expect(wrapper.text()).toContain('不可激活或配置')

    // No toggle switches inside the inactive capability card
    const inactiveCard = wrapper.find('.inactive-capability')
    expect(inactiveCard.find('input[type="checkbox"]').exists()).toBe(false)
  })

  it('allows loading and disabling a revoked setting, and saving it with enabled=false', async () => {
    const revokedClient: Client = {
      id: 'client-prod',
      name: '生产环境平台',
      tenantIds: ['tenant-ops'], // 'tenant-revoked' is no longer authorized
      modelProfileIds: ['conn-qualified'], // 'conn-revoked' is no longer authorized
      enabled: true,
      maxConcurrent: 2,
      agentIds: ['sql-interface'],
      version: 1,
      createdAt: '2026-10-15T00:00:00Z'
    }

    const existingRevokedSetting = {
      clientId: 'client-prod',
      tenantId: 'tenant-revoked',
      modelProfileId: 'conn-revoked',
      enabled: true,
      version: 3
    }

    const revokedModel: Connection = {
      id: 'conn-revoked',
      name: '已停用模型',
      protocol: 'chat_completions',
      baseUrl: 'https://models.example/v1',
      modelId: 'revoked-model',
      authMode: 'bearer',
      outputMode: 'json_schema',
      timeoutSec: 45,
      maxOutputTokens: 8192,
      reasoningEffort: '',
      enabled: false,
      credentialConfigured: true,
      connectionTest: 'passed',
      outputTest: 'passed',
      testedAt: '2026-10-15T01:00:00Z',
      version: 1
    }

    vi.spyOn(agentApi, 'listAgents').mockResolvedValue([])
    vi.spyOn(agentApi, 'getSqlAgentSettings').mockResolvedValue([existingRevokedSetting])
    vi.spyOn(clientApi, 'listClients').mockResolvedValue([revokedClient])
    vi.spyOn(connApi, 'listConnections').mockResolvedValue([sampleConnections[0], revokedModel])

    const saveSpy = vi.spyOn(agentApi, 'saveSqlAgentSetting').mockResolvedValue({
      clientId: 'client-prod',
      tenantId: 'tenant-revoked',
      modelProfileId: 'conn-revoked',
      enabled: false,
      version: 4
    })

    const wrapper = mount(AgentSettingsView)
    await flushPromises()

    // 1. Load the existing revoked setting
    await wrapper.find('.data-table button.btn-link').trigger('click')
    await flushPromises()

    expect((wrapper.find('select#setting-client').element as HTMLSelectElement).value).toBe('client-prod')
    expect((wrapper.find('select#setting-tenant').element as HTMLSelectElement).value).toBe('tenant-revoked')
    expect(wrapper.find('select#setting-tenant').text()).toContain('tenant-revoked (已撤权)')
    expect((wrapper.find('select#setting-model').element as HTMLSelectElement).value).toBe('conn-revoked')
    expect(wrapper.find('select#setting-model').text()).toContain('revoked-model')
    expect(wrapper.find('select#setting-model').text()).toContain('已撤权')

    // Since enabled is true but tenant/model is revoked, save button must be disabled
    expect(wrapper.find('button[type="submit"]').attributes('disabled')).toBeDefined()

    // 2. Turn off enabled switch: must permit saving!
    const switchInput = wrapper.find('.switch input[type="checkbox"]')
    await switchInput.setValue(false)
    await flushPromises()

    expect(wrapper.find('button[type="submit"]').attributes('disabled')).toBeUndefined()

    // 3. Submit save
    await wrapper.find('form.setting-form').trigger('submit.prevent')
    await flushPromises()

    expect(saveSpy).toHaveBeenCalledWith({
      clientId: 'client-prod',
      tenantId: 'tenant-revoked',
      modelProfileId: 'conn-revoked',
      enabled: false,
      version: 3
    })
  })

  it('disables list edit entries during save and protects form from delayed responses or switching', async () => {
    const multiClient: Client = {
      id: 'client-prod',
      name: '生产环境平台',
      tenantIds: ['tenant-a', 'tenant-b'],
      modelProfileIds: ['conn-qualified'],
      enabled: true,
      maxConcurrent: 2,
      agentIds: ['sql-interface'],
      version: 1,
      createdAt: '2026-10-15T00:00:00Z'
    }

    const settingA = {
      clientId: 'client-prod',
      tenantId: 'tenant-a',
      modelProfileId: 'conn-qualified',
      enabled: true,
      version: 1
    }

    const settingB = {
      clientId: 'client-prod',
      tenantId: 'tenant-b',
      modelProfileId: 'conn-qualified',
      enabled: true,
      version: 1
    }

    vi.spyOn(agentApi, 'listAgents').mockResolvedValue([])
    vi.spyOn(agentApi, 'getSqlAgentSettings').mockResolvedValue([settingA, settingB])
    vi.spyOn(clientApi, 'listClients').mockResolvedValue([multiClient])
    vi.spyOn(connApi, 'listConnections').mockResolvedValue([sampleConnections[0]])

    let resolveSaveA: (val: any) => void = () => {}
    const deferredSaveA = new Promise((resolve) => {
      resolveSaveA = resolve
    })
    vi.spyOn(agentApi, 'saveSqlAgentSetting').mockReturnValue(deferredSaveA as any)

    const wrapper = mount(AgentSettingsView)
    await flushPromises()

    // Load setting A
    const editBtns = wrapper.findAll('.data-table button.btn-link')
    await editBtns[0].trigger('click')
    await flushPromises()
    expect((wrapper.find('select#setting-tenant').element as HTMLSelectElement).value).toBe('tenant-a')

    // Submit save for setting A
    await wrapper.find('form.setting-form').trigger('submit.prevent')
    await wrapper.vm.$nextTick()

    // During save: all edit buttons in table MUST be disabled
    const activeEditBtns = wrapper.findAll('.data-table button.btn-link')
    expect(activeEditBtns[0].attributes('disabled')).toBeDefined()
    expect(activeEditBtns[1].attributes('disabled')).toBeDefined()

    // Clicking edit on B must be rejected by the guard
    await activeEditBtns[1].trigger('click')
    await flushPromises()
    expect((wrapper.find('select#setting-tenant').element as HTMLSelectElement).value).toBe('tenant-a')

    // Resolve Save A
    resolveSaveA({
      clientId: 'client-prod',
      tenantId: 'tenant-a',
      modelProfileId: 'conn-qualified',
      enabled: true,
      version: 2
    })
    await flushPromises()

    // Setting A has updated version 2 and active form stayed on tenant-a
    expect((wrapper.find('select#setting-tenant').element as HTMLSelectElement).value).toBe('tenant-a')
    expect(wrapper.text()).toContain('当前配置版本: v2')
  })
})
