import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import TasksView from '@/views/TasksView.vue'
import * as taskApi from '@/api/tasks'
import type { TaskRecord } from '@/types/task'

describe('Tasks View & Cancellation Lifecycle', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  const sampleTasks: TaskRecord[] = [
    {
      id: 'task-active-1',
      clientId: 'client-prod',
      tenantId: 'tenant-a',
      actorId: 'user-001',
      agentId: 'sql-interface',
      status: 'generating',
      createdAt: '2026-10-15T02:00:00Z',
      updatedAt: '2026-10-15T02:00:05Z'
    },
    {
      id: 'task-terminal-ready',
      clientId: 'client-prod',
      tenantId: 'tenant-a',
      actorId: 'user-002',
      agentId: 'sql-interface',
      status: 'ready',
      createdAt: '2026-10-15T01:50:00Z',
      updatedAt: '2026-10-15T01:50:30Z'
    },
    {
      id: 'task-terminal-failed',
      clientId: 'client-prod',
      tenantId: 'tenant-b',
      actorId: 'user-003',
      agentId: 'sql-interface',
      status: 'failed',
      createdAt: '2026-10-15T01:40:00Z',
      updatedAt: '2026-10-15T01:40:20Z',
      errorCode: 'SYNTAX_AST_INVALID'
    }
  ]

  it('renders tasks and disables cancellation on terminal tasks', async () => {
    vi.spyOn(taskApi, 'listTasks').mockResolvedValue(sampleTasks)

    const wrapper = mount(TasksView)
    await flushPromises()

    expect(wrapper.text()).toContain('task-active-1')
    expect(wrapper.text()).toContain('task-terminal-ready')
    expect(wrapper.text()).toContain('task-terminal-failed')
    expect(wrapper.text()).toContain('SYNTAX_AST_INVALID')

    const cancelButtons = wrapper.findAll('button.btn-link.danger')
    expect(cancelButtons.length).toBe(3)

    // Row 1: 'generating' -> Active -> cancel button enabled
    expect(cancelButtons[0].attributes('disabled')).toBeUndefined()

    // Row 2: 'ready' -> Terminal -> cancel button disabled
    expect(cancelButtons[1].attributes('disabled')).toBeDefined()

    // Row 3: 'failed' -> Terminal -> cancel button disabled
    expect(cancelButtons[2].attributes('disabled')).toBeDefined()
  })

  it('strictly adheres to privacy without rendering private context or proposal', async () => {
    vi.spyOn(taskApi, 'listTasks').mockResolvedValue(sampleTasks)

    const wrapper = mount(TasksView)
    await flushPromises()

    // Verify privacy disclaimer is visible
    expect(wrapper.text()).toContain('隐私安全约定')
    expect(wrapper.text()).toContain('不展示任何业务表内容、用户提示词或生成提案')

    // Verify no context or proposal tables/pre blocks
    expect(wrapper.find('.context-box').exists()).toBe(false)
    expect(wrapper.find('.proposal-box').exists()).toBe(false)
  })

  it('cancels active task after confirmation', async () => {
    vi.spyOn(taskApi, 'listTasks').mockResolvedValue(sampleTasks)
    const cancelSpy = vi.spyOn(taskApi, 'cancelTask').mockResolvedValue(undefined)

    const wrapper = mount(TasksView)
    await flushPromises()

    const activeCancelBtn = wrapper.findAll('button.btn-link.danger')[0]
    await activeCancelBtn.trigger('click')
    await flushPromises()

    // Dialog appears
    expect(wrapper.text()).toContain('确认取消任务')
    expect(wrapper.text()).toContain('task-active-1')

    // Confirm cancel
    const confirmBtn = wrapper.find('.modal-dialog .btn-danger')
    await confirmBtn.trigger('click')

    expect(cancelSpy).toHaveBeenCalledWith('task-active-1')
  })

  it('displays real empty state when no tasks exist', async () => {
    vi.spyOn(taskApi, 'listTasks').mockResolvedValue([])

    const wrapper = mount(TasksView)
    await flushPromises()

    expect(wrapper.text()).toContain('暂无任务记录')
    expect(wrapper.find('table.data-table').exists()).toBe(false)
  })
})
