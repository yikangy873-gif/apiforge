import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import ClientsView from '@/views/ClientsView.vue'
import CredentialModal from '@/components/common/CredentialModal.vue'
import * as clientApi from '@/api/clients'
import * as connApi from '@/api/connections'
import type { Client } from '@/types/client'

describe('Clients View & Credential Lifecycle', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  const existingClient: Client = {
    id: 'client-1',
    name: '业务系统A',
    tenantIds: ['tenant-1'],
    modelProfileIds: [],
    enabled: true,
    maxConcurrent: 1,
    agentIds: ['sql-interface'],
    version: 1,
    createdAt: '2026-10-15T00:00:00Z'
  }

  it('displays once-only credential upon creation and clears it from memory on close', async () => {
    vi.spyOn(clientApi, 'listClients').mockResolvedValue([])
    vi.spyOn(connApi, 'listConnections').mockResolvedValue([])

    const createSpy = vi.spyOn(clientApi, 'createClient').mockResolvedValue({
      client: {
        ...existingClient,
        name: '新建系统'
      },
      credential: 'secret_token_one_time_view_only_12345'
    })

    const wrapper = mount(ClientsView)
    await flushPromises()

    // Open create modal
    await wrapper.find('.header-action-row button').trigger('click')

    // Fill form
    await wrapper.find('input#client-name').setValue('新建系统')
    await wrapper.find('input#client-tenants').setValue('tenant-a, tenant-b')

    // Submit form
    await wrapper.find('form.modal-body').trigger('submit.prevent')

    expect(createSpy).toHaveBeenCalledWith({
      name: '新建系统',
      tenantIds: ['tenant-a', 'tenant-b'],
      modelProfileIds: [],
      maxConcurrent: 1,
      enabled: true
    })

    await flushPromises()

    // Create modal MUST be closed (not stuck open due to saving guard)
    expect(wrapper.find('.client-dialog').exists()).toBe(false)

    // Credential modal should now be open and display the secret
    expect(wrapper.text()).toContain('secret_token_one_time_view_only_12345')
    expect(wrapper.text()).toContain('仅在当前弹窗中展示一次')

    // Click "我已保存，关闭窗口" inside CredentialModal
    const credModal = wrapper.findComponent(CredentialModal)
    expect(credModal.exists()).toBe(true)
    const closeBtn = credModal.find('.modal-footer button.btn-primary')
    await closeBtn.trigger('click')
    await flushPromises()

    // Credential MUST be cleared from memory!
    expect(wrapper.text()).not.toContain('secret_token_one_time_view_only_12345')
  })

  it('closes edit modal after successful update', async () => {
    vi.spyOn(clientApi, 'listClients').mockResolvedValue([existingClient])
    vi.spyOn(connApi, 'listConnections').mockResolvedValue([])
    const updateSpy = vi.spyOn(clientApi, 'updateClient').mockResolvedValue({
      ...existingClient,
      name: '业务系统A-已修改'
    })

    const wrapper = mount(ClientsView)
    await flushPromises()

    // Click edit
    const editBtn = wrapper.findAll('button.btn-link')[0]
    await editBtn.trigger('click')
    expect(wrapper.find('.client-dialog').exists()).toBe(true)

    // Save
    await wrapper.find('form.modal-body').trigger('submit.prevent')
    await flushPromises()

    expect(updateSpy).toHaveBeenCalled()
    expect(wrapper.find('.client-dialog').exists()).toBe(false)
  })

  it('prompts rotate confirmation with invalidation warning before rotating', async () => {
    vi.spyOn(clientApi, 'listClients').mockResolvedValue([existingClient])
    vi.spyOn(connApi, 'listConnections').mockResolvedValue([])
    const rotateSpy = vi.spyOn(clientApi, 'rotateClientCredential').mockResolvedValue({
      client: existingClient,
      credential: 'new_rotated_secret_999'
    })

    const wrapper = mount(ClientsView)
    await flushPromises()

    // Click "轮换凭据"
    const rotateBtn = wrapper.findAll('button.btn-link')[1] // Edit, Rotate, Delete
    await rotateBtn.trigger('click')

    // Confirmation dialog appears with clear invalidation warning
    expect(wrapper.text()).toContain('确认轮换调用凭据')
    expect(wrapper.text()).toContain('立即使所有业务系统失效')

    // Confirm rotate
    const confirmBtn = wrapper.find('.modal-dialog .btn-danger')
    await confirmBtn.trigger('click')

    expect(rotateSpy).toHaveBeenCalledWith('client-1', 1)

    await flushPromises()

    // Shows new credential modal
    expect(wrapper.text()).toContain('new_rotated_secret_999')
  })
})
