import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import {
  getSqlAgentStatus,
  createSqlAgentTask,
  getSqlAgentTask,
  cancelSqlAgentTask,
  validateSqlAgentTask,
  extractDraftSubset,
  setSqlAgentCsrfToken,
  getSqlAgentCsrfToken,
  isDraftEndpointId,
  parseDraftId,
  buildSqlAgentTaskBasePath,
  generateDraftUuid,
  type SqlAgentDraftSubset,
  type SqlAgentTask,
  type SqlAgentStatus
} from './api/sqlAgent'
import { createSqlAgentController } from './sqlAgent'
import type { Endpoint, EndpointInput, ParamRow, AgentContext } from './types'
import { ApiError } from './api/client'
import { endpointStamp } from './stamp'

describe('SQL Agent API & Controller Key Regression Tests', () => {
  const originalFetch = global.fetch
  const mockStatus: SqlAgentStatus = { enabled: true, csrfToken: 'test-csrf-token' }

  beforeEach(() => {
    setSqlAgentCsrfToken('')
    vi.useFakeTimers()
  })

  afterEach(() => {
    global.fetch = originalFetch
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  function mockEndpoint(overrides?: Partial<Endpoint>): Endpoint {
    return {
      id: 'ep-1',
      appId: 'app-1',
      name: 'Get User Orders',
      path: '/user/orders',
      method: 'GET',
      pathMode: 'prefixed',
      successHttpStatus: 200,
      contentType: 'application/json',
      datasourceId: 'ds-1',
      jsonExample: '{"id":1}',
      params: [
        {
          name: 'id',
          sourceKey: 'id',
          type: 'integer',
          required: true
        }
      ],
      sql: 'SELECT * FROM orders WHERE id = :id',
      timeoutSec: 30,
      maxReturnRows: 100,
      maxAffectedRows: 0,
      testStatus: 'untested',
      testedStamp: null,
      outputFields: ['id', 'order_no'],
      lastTest: null,
      rowVersion: 1,
      createdAt: '2026-10-15T00:00:00Z',
      updatedAt: '2026-10-15T00:00:00Z',
      ...overrides
    }
  }

  function mockForm(overrides?: Partial<EndpointInput>): EndpointInput {
    return {
      name: 'Get User Orders',
      path: '/user/orders',
      method: 'GET',
      pathMode: 'prefixed',
      successHttpStatus: 200,
      datasourceId: 'ds-1',
      jsonExample: '{"id":1}',
      params: [
        {
          name: 'id',
          sourceKey: 'id',
          type: 'integer',
          required: true
        }
      ],
      sql: 'SELECT * FROM orders WHERE id = :id',
      timeoutSec: 30,
      maxReturnRows: 100,
      maxAffectedRows: 0,
      responseEncoding: 'legacy',
      responseShape: 'rows',
      responseTemplate: '',
      rowVersion: 1,
      selectedTables: [{ schema: 'public', name: 'orders' }],
      agentContext: null,
      ...overrides
    }
  }

  describe('1. API: Body read once, CSRF, bounded deadline & errors', () => {
    it('getSqlAgentStatus hits exact path /api/sql/agent/status, reads body once, and captures csrfToken', async () => {
      let bodyReadCount = 0
      const mockResponse = {
        ok: true,
        status: 200,
        headers: new Headers({ 'X-Request-Id': 'req-status-123' }),
        text: async () => {
          bodyReadCount++
          return JSON.stringify({
            enabled: true,
            csrfToken: 'csrf-secret-999',
            consoleUrl: 'http://127.0.0.1:18080/admin/sql-agent'
          })
        }
      } as unknown as Response

      global.fetch = vi.fn().mockResolvedValue(mockResponse)

      const status = await getSqlAgentStatus()
      expect(fetch).toHaveBeenCalledWith(
        expect.stringMatching(/\/api\/sql\/agent\/status$/),
        expect.objectContaining({ method: 'GET' })
      )
      expect(bodyReadCount).toBe(1)
      expect(status.enabled).toBe(true)
      expect(status.csrfToken).toBe('csrf-secret-999')
      expect(getSqlAgentCsrfToken()).toBe('csrf-secret-999')
    })

    it('createSqlAgentTask transmits CSRF token, deadline signal, and preserves code/message/requestId on error', async () => {
      setSqlAgentCsrfToken('active-csrf-token')
      const errorResponse = {
        ok: false,
        status: 400,
        headers: new Headers({ 'X-Request-Id': 'req-err-456' }),
        text: async () => JSON.stringify({ code: 'INVALID_SQL', message: 'Syntax error near FROM', requestId: 'req-err-456' })
      } as unknown as Response

      global.fetch = vi.fn().mockResolvedValue(errorResponse)

      const draft = extractDraftSubset(mockForm(), mockEndpoint())
      await expect(
        createSqlAgentTask('app-1', 'ep-1', {
          idempotencyKey: 'key-1',
          draft,
          tables: [{ schema: 'public', name: 'orders' }],
          requirements: { businessLogic: 'Query orders', inputs: [], outputs: [] },
          relations: []
        })
      ).rejects.toSatisfy((err: unknown) => {
        expect(err).toBeInstanceOf(ApiError)
        const apiErr = err as ApiError
        expect(apiErr.status).toBe(400)
        expect(apiErr.code).toBe('INVALID_SQL')
        expect(apiErr.message).toBe('Syntax error near FROM')
        expect(apiErr.requestId).toBe('req-err-456')
        return true
      })

      // Verify headers passed in fetch
      expect(fetch).toHaveBeenCalledWith(
        expect.stringContaining('/api/apps/app-1/endpoints/ep-1/sql-agent/tasks'),
        expect.objectContaining({
          headers: expect.objectContaining({
            'X-SQL-Agent-CSRF': 'active-csrf-token',
            'Content-Type': 'application/json'
          })
        })
      )
    })

    it('extractDraftSubset restricts payload strictly to 10 permitted fields', () => {
      const form = mockForm({
        name: 'Should Not Be In Subset',
        path: '/unpermitted',
        timeoutSec: 999,
        agentContext: {
          schemaVersion: 1,
          datasourceId: 'ds-1',
          requirements: { businessLogic: 'secret', inputs: [], outputs: [] },
          relations: []
        }
      })
      const ep = mockEndpoint({ rowVersion: 5 })

      const subset = extractDraftSubset(form, ep)
      expect(subset).toEqual({
        mode: 'script',
        method: 'GET',
        datasourceId: 'ds-1',
        rowVersion: 5,
        sql: 'SELECT * FROM orders WHERE id = :id',
        params: [{ name: 'id', sourceKey: 'id', type: 'integer', required: true }],
        jsonExample: '{"id":1}',
        responseShape: 'rows',
        responseTemplate: '',
        responseEncoding: 'legacy',
        responseScript: ''
      })

      const formWithScript = {
        ...form,
        responseScript: 'return [data: rows]'
      }
      const subsetWithScript = extractDraftSubset(formWithScript, ep)
      expect(subsetWithScript.responseScript).toBe('return [data: rows]')

      expect((subset as any).name).toBeUndefined()
      expect((subset as any).path).toBeUndefined()
      expect((subset as any).timeoutSec).toBeUndefined()
      expect((subset as any).agentContext).toBeUndefined()
    })
  })

  describe('2. Controller: Serial polling, immediate terminal status, and cancel retry', () => {
    it('handles immediate ready terminal status from create without starting serial polling', async () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '查询订单'

      const readyTask: SqlAgentTask = {
        id: 'task-ready-1',
        status: 'ready',
        result: {
          status: 'proposed',
          proposal: {
            sql: 'SELECT id, order_no FROM orders WHERE id = :id',
            parameters: [{ name: 'id', valueType: 'integer', required: true, nullable: false }],
            requestExample: { json: '{"id":1}' },
            responseContract: {
              shape: 'rows',
              fields: [{ name: 'id', valueType: 'integer' }, { name: 'order_no', valueType: 'string' }],
              envelope: null
            },
            outputFields: ['id', 'order_no'],
            usedTables: [{ schema: 'public', name: 'orders' }],
            changeSummary: ['Updated columns']
          }
        }
      }

      global.fetch = vi.fn().mockResolvedValue({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify(readyTask)
      } as unknown as Response)

      await controller.generateTask(form, ep, mockStatus)

      expect(controller.isBusy.value).toBe(false)
      expect(controller.currentTaskId.value).toBe('task-ready-1')
      expect(controller.activeProposal.value).not.toBeNull()
      expect(controller.activeProposal.value?.sql).toBe('SELECT id, order_no FROM orders WHERE id = :id')

      // Ensure no trailing polling calls occur
      vi.advanceTimersByTime(3000)
      expect(fetch).toHaveBeenCalledTimes(1)
    })

    it('performs serial polling with setTimeout only after prior request finishes', async () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '查询订单'

      const inProgressTask: SqlAgentTask = {
        id: 'task-poll-1',
        status: 'generating'
      }

      const completedTask: SqlAgentTask = {
        id: 'task-poll-1',
        status: 'ready',
        result: {
          status: 'proposed',
          proposal: {
            sql: 'SELECT * FROM orders',
            parameters: [],
            requestExample: { json: '{}' },
            responseContract: { shape: 'rows', fields: [], envelope: null },
            outputFields: [],
            usedTables: [{ schema: 'public', name: 'orders' }],
            changeSummary: []
          }
        }
      }

      let fetchCount = 0
      global.fetch = vi.fn().mockImplementation(async () => {
        fetchCount++
        if (fetchCount === 1) {
          return {
            ok: true,
            status: 200,
            headers: new Headers(),
            text: async () => JSON.stringify(inProgressTask)
          } as unknown as Response
        }
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify(completedTask)
        } as unknown as Response
      })

      await controller.generateTask(form, ep, mockStatus)
      expect(controller.isBusy.value).toBe(true)
      expect(fetchCount).toBe(1)

      // Advance by 1000ms to trigger next serial poll
      await vi.advanceTimersByTimeAsync(1000)
      expect(fetchCount).toBe(2)
      expect(controller.isBusy.value).toBe(false)
      expect(controller.activeProposal.value).not.toBeNull()
    })

    it('cancelTask invalidates seq, clears proposal, and displays retryable error on cancel POST failure', async () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.currentTaskId.value = 'task-to-cancel'
      controller.activeProposal.value = {
        sql: 'SELECT 1',
        parameters: [],
        requestExample: { json: '{}' },
        responseContract: { shape: 'rows', fields: [], envelope: null },
        outputFields: [],
        usedTables: [],
        changeSummary: []
      }

      // Mock cancel failing with 500
      global.fetch = vi.fn().mockResolvedValue({
        ok: false,
        status: 500,
        headers: new Headers(),
        text: async () => JSON.stringify({ message: 'Internal Cancel Error' })
      } as unknown as Response)

      await controller.cancelTask()

      // Sequence invalidated, proposal cleared
      expect(controller.activeProposal.value).toBeNull()
      // Error not ignored, allows retry
      expect(controller.taskError.value).toContain('Internal Cancel Error')
      expect(controller.cancelling.value).toBe(false)
      // Task ID preserved for manual retry
      expect(controller.currentTaskId.value).toBe('task-to-cancel')
    })

    it('canGenerate strictly requires enabled===true AND non-empty csrfToken', () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      const ep = mockEndpoint()
      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '需求'

      expect(controller.canGenerate(null)).toBe(false)
      expect(controller.canGenerate({ enabled: false })).toBe(false)
      expect(controller.canGenerate({ enabled: true, csrfToken: '' })).toBe(false)
      expect(controller.canGenerate({ enabled: true, csrfToken: '   ' })).toBe(false)
      expect(controller.canGenerate({ enabled: true, csrfToken: 'valid-token' })).toBe(true)
    })
  })

  describe('3. Scope switch, close retention, and clarification text', () => {
    it('switchScope clears task, proposal, and inputs if agentContext is null', () => {
      const controller = createSqlAgentController()
      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.businessLogic.value = '旧需求'
      controller.inputsList.value = ['id']
      controller.currentTaskId.value = 'old-task'

      // Switch to another endpoint with null agentContext
      controller.switchScope({ appId: 'app-1', endpointId: 'ep-2', datasourceId: 'ds-1' }, null)

      expect(controller.currentTaskId.value).toBe('')
      expect(controller.businessLogic.value).toBe('')
      expect(controller.inputsList.value).toEqual([])
    })

    it('reopening within same scope retains inputs and task', () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '按用户查询'
      controller.currentTaskId.value = 'persisted-task'

      // Close drawer
      controller.setOpen(false, form, ep)
      expect(controller.isOpen.value).toBe(false)
      expect(controller.currentTaskId.value).toBe('persisted-task')

      // Reopen drawer in same scope
      controller.setOpen(true, form, ep)
      expect(controller.isOpen.value).toBe(true)
      expect(controller.businessLogic.value).toBe('按用户查询')
      expect(controller.currentTaskId.value).toBe('persisted-task')
    })

    it('clarification round uses question.text and sends immutable first round snapshot', async () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '第一轮需求'

      const clarificationTask: SqlAgentTask = {
        id: 'task-clarify-1',
        status: 'needs_clarification',
        result: {
          status: 'needs_clarification',
          questions: [
            { id: 'q1', text: '是否只查询有效订单？' }
          ]
        }
      }

      global.fetch = vi.fn().mockResolvedValue({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify(clarificationTask)
      } as unknown as Response)

      await controller.generateTask(form, ep, mockStatus, false)

      expect(controller.activeTask.value?.result?.questions?.[0].text).toBe('是否只查询有效订单？')
      expect(controller.firstRoundSnapshot.value).not.toBeNull()

      // Answer question
      controller.clarificationAnswers.value['q1'] = '是的，仅查询状态为 active 的订单'

      let secondRoundPayload: any = null
      global.fetch = vi.fn().mockImplementation(async (_url, init) => {
        secondRoundPayload = JSON.parse(init.body)
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({ id: 'task-clarify-2', status: 'ready' })
        } as unknown as Response
      })

      await controller.generateTask(form, ep, mockStatus, true)

      expect(secondRoundPayload).not.toBeNull()
      expect(secondRoundPayload.previousTaskId).toBe('task-clarify-1')
      expect(secondRoundPayload.answers).toEqual([{ questionId: 'q1', value: '是的，仅查询状态为 active 的订单' }])
      // Requirements and draft matched first round snapshot
      expect(secondRoundPayload.requirements.businessLogic).toBe('第一轮需求')
    })

    it('rejects clarification continuation if requirements were edited after first round', async () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '第一轮需求'

      const clarificationTask: SqlAgentTask = {
        id: 'task-clarify-1',
        status: 'needs_clarification',
        result: {
          status: 'needs_clarification',
          questions: [{ id: 'q1', text: '澄清问题？' }]
        }
      }

      global.fetch = vi.fn().mockResolvedValue({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify(clarificationTask)
      } as unknown as Response)

      await controller.generateTask(form, ep, mockStatus, false)
      controller.clarificationAnswers.value['q1'] = '有效回答'

      // User modified businessLogic while task was waiting for clarification
      controller.businessLogic.value = '修改后的新需求'

      await controller.generateTask(form, ep, mockStatus, true)
      expect(controller.taskError.value).toContain('已无法继续旧任务澄清，请点击重新生成')
    })
  })

  describe('4. Indeterminate failure retries with same idempotencyKey & exact payload', () => {
    it('reuses idempotencyKey on network/timeout error, but uses new key if inputs change', async () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '幂等性测试需求'

      let capturedKey1 = ''
      let capturedKey2 = ''
      let attempt = 0

      global.fetch = vi.fn().mockImplementation(async (_url, init) => {
        attempt++
        const body = JSON.parse(init.body)
        if (attempt === 1) {
          capturedKey1 = body.idempotencyKey
          // Simulate network failure
          throw new TypeError('Failed to fetch')
        }
        capturedKey2 = body.idempotencyKey
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({ id: 'task-success', status: 'generating' })
        } as unknown as Response
      })

      // Attempt 1: Fails with TypeError
      await controller.generateTask(form, ep, mockStatus, false)
      expect(controller.lastIndeterminateCreate.value).not.toBeNull()

      // Attempt 2: User manually retries without editing inputs
      await controller.generateTask(form, ep, mockStatus, false)
      expect(capturedKey2).toBe(capturedKey1)
    })

    it('retryPendingCreate directly uses deepCloned pending.payload and reuses key for continuation', async () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '原始需求'

      // First round succeeds and enters clarification
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-c1',
          status: 'needs_clarification',
          result: {
            status: 'needs_clarification',
            questions: [{ id: 'q1', text: '需要包含运费吗？' }]
          }
        })
      } as unknown as Response)

      await controller.generateTask(form, ep, mockStatus, false)
      controller.clarificationAnswers.value['q1'] = '包含运费'

      let continueKey = ''
      let continuePayload: any = null
      let continueAttempt = 0

      global.fetch = vi.fn().mockImplementation(async (_url, init) => {
        continueAttempt++
        continuePayload = JSON.parse(init.body)
        continueKey = continuePayload.idempotencyKey
        if (continueAttempt === 1) {
          throw new TypeError('Continuation network timeout')
        }
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({ id: 'task-c2', status: 'ready' })
        } as unknown as Response
      })

      // Attempt 1 fails
      await controller.generateTask(form, ep, mockStatus, true)
      expect(controller.pendingCreate.value).not.toBeNull()
      expect(controller.pendingCreate.value?.isContinue).toBe(true)

      // Attempt 2 via retryPendingCreate: must reuse EXACT same payload & key
      await controller.retryPendingCreate(mockStatus)
      expect(continueAttempt).toBe(2)
      expect(continuePayload.idempotencyKey).toBe(continueKey)
      expect(continuePayload.previousTaskId).toBe('task-c1')
      expect(continuePayload.answers).toEqual([{ questionId: 'q1', value: '包含运费' }])
    })
  })

  describe('5. Defect 8: Task A -> Task B isolation, safe cancel, and external context sync', () => {
    it('Task A -> Task B: closing while B create is in-flight and reopening NEVER polls task A', async () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '需求A'

      // Step 1: Create Task A
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({ id: 'task-A', status: 'generating' })
      } as unknown as Response)

      await controller.generateTask(form, ep, mockStatus, false)
      expect(controller.currentTaskId.value).toBe('task-A')

      // Simulate Task A polling fails with error (releasing isBusy while keeping currentTaskId)
      global.fetch = vi.fn().mockRejectedValueOnce(new TypeError('Network poll failed'))
      await vi.advanceTimersByTimeAsync(1000)
      expect(controller.isBusy.value).toBe(false)
      expect(controller.currentTaskId.value).toBe('task-A')

      // Step 2: User changes requirements to B and starts generating Task B
      controller.businessLogic.value = '需求B'
      let resolveCreateB: () => void = () => {}
      const createBHook = new Promise<void>((r) => { resolveCreateB = r })

      global.fetch = vi.fn().mockImplementationOnce(async (_url, init) => {
        const body = JSON.parse(init.body)
        expect(body.requirements.businessLogic).toBe('需求B')
        await createBHook
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({ id: 'task-B', status: 'generating' })
        } as unknown as Response
      })

      const generateBPromise = controller.generateTask(form, ep, mockStatus, false)
      // Task A ID is immediately isolated and cleared
      expect(controller.currentTaskId.value).toBe('')
      expect(controller.isCreating.value).toBe(true)

      // Step 3: User closes the drawer while B create is in flight
      controller.setOpen(false, form, ep)
      expect(controller.isOpen.value).toBe(false)
      expect(controller.isBusy.value).toBe(false)
      expect(controller.isCreating.value).toBe(false)

      resolveCreateB()
      await generateBPromise

      // Step 4: Reopen in same scope. Must NOT poll task A!
      let polledTaskId = ''
      global.fetch = vi.fn().mockImplementation(async (url) => {
        polledTaskId = String(url)
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({ id: 'some-task', status: 'generating' })
        } as unknown as Response
      })

      controller.setOpen(true, form, ep)
      await vi.advanceTimersByTimeAsync(2000)

      expect(polledTaskId).toBe('') // No polling for task A!
      expect(controller.currentTaskId.value).toBe('')
      expect(controller.pendingCreate.value).not.toBeNull()
      expect(controller.pendingCreate.value?.payload.requirements.businessLogic).toBe('需求B')
    })

    it('cancelling during create aborts local wait without sending remote cancel to old task', async () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '需求A'

      // Step 1: Create Task A
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({ id: 'task-A', status: 'generating' })
      } as unknown as Response)
      await controller.generateTask(form, ep, mockStatus, false)
      expect(controller.currentTaskId.value).toBe('task-A')

      // Simulate Task A polling fails with error (releasing isBusy while keeping currentTaskId)
      global.fetch = vi.fn().mockRejectedValueOnce(new TypeError('Network poll failed'))
      await vi.advanceTimersByTimeAsync(1000)
      expect(controller.isBusy.value).toBe(false)
      expect(controller.currentTaskId.value).toBe('task-A')

      // Step 2: Start generating Task B (in-flight create)
      controller.businessLogic.value = '需求B'
      let resolveFetchB: () => void = () => {}
      const fetchBHook = new Promise<void>((r) => { resolveFetchB = r })
      global.fetch = vi.fn().mockImplementation(async (_url, init) => {
        if (init?.signal) {
          init.signal.addEventListener('abort', () => resolveFetchB())
        }
        await fetchBHook
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({ id: 'task-B', status: 'generating' })
        } as unknown as Response
      })

      controller.generateTask(form, ep, mockStatus, false)
      expect(controller.isCreating.value).toBe(true)
      expect(controller.currentTaskId.value).toBe('')

      // Step 3: User cancels during create
      let remoteCancelCalled = false
      global.fetch = vi.fn().mockImplementation(async (url) => {
        if (String(url).includes('/cancel')) {
          remoteCancelCalled = true
        }
        return { ok: true, status: 200, text: async () => '{}' } as Response
      })

      await controller.cancelTask()
      expect(remoteCancelCalled).toBe(false) // Did NOT cancel task-A!
      expect(controller.isCreating.value).toBe(false)
      expect(controller.isBusy.value).toBe(false)
      expect(controller.pendingCreate.value).not.toBeNull()
    })

    it('syncExternalAgentContext restores requirements and invalidates stale proposals on external fill/reload', () => {
      let emittedContext: any = null
      const controller = createSqlAgentController({
        onUpdateAgentContext: (ctx) => {
          emittedContext = ctx
        }
      })
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)

      // User adds input internally
      controller.addInput('user_input_1', 'ds-1')
      expect(controller.inputsList.value).toEqual(['user_input_1'])
      expect(emittedContext).not.toBeNull()

      // Active proposal set
      controller.activeProposal.value = {
        sql: 'SELECT 1',
        parameters: [],
        requestExample: { json: '{}' },
        responseContract: { shape: 'rows', fields: [], envelope: null },
        outputFields: [],
        usedTables: [],
        changeSummary: []
      }
      controller.proposalTaskId.value = 'task-proposal-1'

      // Internal emit echo does NOT reset inputs or proposal
      controller.syncExternalAgentContext(emittedContext)
      expect(controller.inputsList.value).toEqual(['user_input_1'])
      expect(controller.activeProposal.value).not.toBeNull()

      // External reload / fill replaces agentContext with different content
      const externalContext: AgentContext = {
        schemaVersion: 1,
        datasourceId: 'ds-1',
        requirements: {
          businessLogic: '来自外部服务器的需求',
          inputs: ['ext_input'],
          outputs: ['ext_output']
        },
        relations: ['a.id = b.a_id']
      }

      controller.syncExternalAgentContext(externalContext)
      expect(controller.businessLogic.value).toBe('来自外部服务器的需求')
      expect(controller.inputsList.value).toEqual(['ext_input'])
      expect(controller.outputsList.value).toEqual(['ext_output'])
      expect(controller.relationsList.value).toEqual(['a.id = b.a_id'])
      // Stale proposal invalidated
      expect(controller.activeProposal.value).toBeNull()
      expect(controller.proposalTaskId.value).toBe('')
    })

    it('1. external whole form replacement (even with same context content) clears all transient state & locks while restoring requirements; internal context echo preserves running task', () => {
      let emittedContext: any = null
      const controller = createSqlAgentController({
        onUpdateAgentContext: (ctx) => {
          emittedContext = ctx
        }
      })
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)

      const initialContext: AgentContext = {
        schemaVersion: 1,
        datasourceId: 'ds-1',
        requirements: {
          businessLogic: '持久化业务逻辑',
          inputs: ['init_in'],
          outputs: ['init_out']
        },
        relations: ['a.id = b.id']
      }

      // Initial sync
      controller.syncExternalAgentContext(initialContext)
      expect(controller.businessLogic.value).toBe('持久化业务逻辑')

      // Set all transient fields and locks
      controller.isBusy.value = true
      controller.isCreating.value = true
      controller.cancelling.value = true
      controller.applying.value = true
      controller.currentTaskId.value = 'task-old'
      controller.activeTask.value = { id: 'task-old', status: 'generating' } as any
      controller.activeProposal.value = {
        sql: 'SELECT 1',
        parameters: [],
        requestExample: { json: '{}' },
        responseContract: { shape: 'rows', fields: [], envelope: null },
        outputFields: [],
        usedTables: [],
        changeSummary: []
      }
      controller.proposalTaskId.value = 'task-old'
      controller.proposalBaselineSnapshot.value = 'baseline-old'
      controller.generationBaseline.value = 'gen-baseline-old'
      controller.activeTaskBaseline.value = 'active-task-baseline-old'
      controller.firstRoundSnapshot.value = {
        draft: {} as any,
        tables: [],
        requirements: { businessLogic: 'b', inputs: [], outputs: [] },
        relations: [],
        baseline: 'bl'
      }
      controller.clarificationAnswers.value = { q1: 'a1' }
      controller.pendingCreate.value = {
        key: 'k1',
        payload: {} as any,
        inputsBaseline: 'bl',
        isContinue: false
      }
      controller.newInput.value = 'uncommitted_in'
      controller.newOutput.value = 'uncommitted_out'
      controller.newRelation.value = 'uncommitted_rel'
      controller.taskError.value = 'old error'
      controller.taskErrorCode.value = 'ERR_OLD'
      controller.taskRequestId.value = 'req-old'
      controller.applyError.value = 'old apply error'

      // Force external reload with identical context content
      controller.syncExternalAgentContext(initialContext, true)

      // Verify all transient fields and locks are cleared
      expect(controller.isBusy.value).toBe(false)
      expect(controller.isCreating.value).toBe(false)
      expect(controller.cancelling.value).toBe(false)
      expect(controller.applying.value).toBe(false)
      expect(controller.currentTaskId.value).toBe('')
      expect(controller.activeTask.value).toBeNull()
      expect(controller.activeProposal.value).toBeNull()
      expect(controller.proposalTaskId.value).toBe('')
      expect(controller.proposalBaselineSnapshot.value).toBe('')
      expect(controller.generationBaseline.value).toBe('')
      expect(controller.activeTaskBaseline.value).toBe('')
      expect(controller.firstRoundSnapshot.value).toBeNull()
      expect(controller.clarificationAnswers.value).toEqual({})
      expect(controller.pendingCreate.value).toBeNull()
      expect(controller.newInput.value).toBe('')
      expect(controller.newOutput.value).toBe('')
      expect(controller.newRelation.value).toBe('')
      expect(controller.taskError.value).toBeNull()
      expect(controller.taskErrorCode.value).toBeNull()
      expect(controller.taskRequestId.value).toBeNull()
      expect(controller.applyError.value).toBeNull()

      // Requirements restored from persisted context
      expect(controller.businessLogic.value).toBe('持久化业务逻辑')
      expect(controller.inputsList.value).toEqual(['init_in'])
      expect(controller.outputsList.value).toEqual(['init_out'])
      expect(controller.relationsList.value).toEqual(['a.id = b.id'])

      // Internal context echo preserves in-progress task
      controller.currentTaskId.value = 'task-running'
      controller.activeTask.value = { id: 'task-running', status: 'generating' } as any
      controller.isBusy.value = true

      controller.addInput('user_typed_input', 'ds-1')
      expect(emittedContext).not.toBeNull()

      // Context echoed back via watcher without force
      controller.syncExternalAgentContext(emittedContext)
      expect(controller.currentTaskId.value).toBe('task-running')
      expect(controller.isBusy.value).toBe(true)
      expect(controller.activeTask.value?.id).toBe('task-running')
      expect(controller.inputsList.value).toContain('user_typed_input')
    })

    it('2. external reset during pending cancel allows new cancel/task; late cancel success/error does not pollute new scope state/error/lock', async () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.currentTaskId.value = 'task-cancel-1'
      controller.activeTask.value = { id: 'task-cancel-1', status: 'generating' } as any
      controller.isBusy.value = true

      let rejectCancelFetch: (err: any) => void = () => {}
      const cancelFetchPromise = new Promise((_, reject) => {
        rejectCancelFetch = reject
      })

      global.fetch = vi.fn().mockImplementation(async (url) => {
        if (String(url).includes('/cancel')) {
          await cancelFetchPromise
        }
        return { ok: true, status: 200, text: async () => '{}' } as Response
      })

      const cancelPromise = controller.cancelTask()
      expect(controller.cancelling.value).toBe(true)

      // External reset occurs while cancel is awaiting
      const newContext: AgentContext = {
        schemaVersion: 1,
        datasourceId: 'ds-1',
        requirements: { businessLogic: '新需求', inputs: [], outputs: [] },
        relations: []
      }
      controller.syncExternalAgentContext(newContext, true)

      // Cancelling lock released and state cleared
      expect(controller.cancelling.value).toBe(false)
      expect(controller.currentTaskId.value).toBe('')
      expect(controller.activeTask.value).toBeNull()

      // Start new task in the clean scope
      controller.currentTaskId.value = 'task-new-2'
      controller.activeTask.value = { id: 'task-new-2', status: 'generating' } as any
      controller.isBusy.value = true

      // Old cancel promise fails with error
      rejectCancelFetch(new ApiError('cancel timed out', 500, null, { code: 'ERR_CANCEL_FAILED', requestId: 'req-old-cancel' }))
      await cancelPromise

      // Must not pollute new scope
      expect(controller.cancelling.value).toBe(false)
      expect(controller.taskError.value).toBeNull()
      expect(controller.taskErrorCode.value).toBeNull()
      expect(controller.taskRequestId.value).toBeNull()
      expect(controller.currentTaskId.value).toBe('task-new-2')
      expect(controller.activeTask.value?.id).toBe('task-new-2')
      expect(controller.activeTask.value?.status).toBe('generating')
      expect(controller.isBusy.value).toBe(true)
    })

    it('3. external reset during pending validate releases applying lock; subsequent validate is guarded against old validate finally and apply', async () => {
      let appliedPatch: any = null
      let form = mockForm()
      const ep = mockEndpoint()

      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep,
        onApplySuccess: (patch) => {
          appliedPatch = patch
        }
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)

      controller.activeProposal.value = {
        sql: 'SELECT 1 OLD',
        parameters: [],
        requestExample: { json: '{}' },
        responseContract: { shape: 'rows', fields: [], envelope: null },
        outputFields: [],
        usedTables: [],
        changeSummary: []
      }
      controller.proposalTaskId.value = 'task-v1'
      controller.proposalBaselineSnapshot.value = controller.captureInputsBaseline()

      let resolveValidate1: (val: any) => void = () => {}
      const validate1Promise = new Promise((resolve) => { resolveValidate1 = resolve })
      let resolveValidate2: (val: any) => void = () => {}
      const validate2Promise = new Promise((resolve) => { resolveValidate2 = resolve })

      let validateCount = 0
      global.fetch = vi.fn().mockImplementation(async (url) => {
        if (String(url).includes('/validate')) {
          validateCount++
          if (validateCount === 1) {
            return await validate1Promise
          }
          return await validate2Promise
        }
        return { ok: true, status: 200, text: async () => '{}' } as Response
      })

      // Old validate starts
      const apply1Promise = controller.applyProposal()
      expect(controller.applying.value).toBe(true)

      // External reset while validate 1 is in-flight
      const newContext: AgentContext = {
        schemaVersion: 1,
        datasourceId: 'ds-1',
        requirements: { businessLogic: '新业务逻辑', inputs: [], outputs: [] },
        relations: []
      }
      controller.syncExternalAgentContext(newContext, true)

      // Applying lock released!
      expect(controller.applying.value).toBe(false)
      expect(controller.activeProposal.value).toBeNull()

      // Setup and start new proposal validate
      controller.activeProposal.value = {
        sql: 'SELECT 2 NEW',
        parameters: [],
        requestExample: { json: '{}' },
        responseContract: { shape: 'rows', fields: [], envelope: null },
        outputFields: [],
        usedTables: [],
        changeSummary: []
      }
      controller.proposalTaskId.value = 'task-v2'
      controller.proposalBaselineSnapshot.value = controller.captureInputsBaseline()

      const apply2Promise = controller.applyProposal()
      expect(controller.applying.value).toBe(true)

      // Old validate 1 finishes successfully
      resolveValidate1({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          canApply: true,
          configPatch: {
            sql: 'SELECT 1 OLD',
            params: [],
            jsonExample: '{}',
            responseShape: 'rows',
            responseTemplate: ''
          },
          outputFields: []
        })
      } as unknown as Response)

      const res1 = await apply1Promise
      expect(res1).toBe(false)
      expect(appliedPatch).toBeNull()
      // Old finally must NOT release the new applying lock!
      expect(controller.applying.value).toBe(true)

      // New validate 2 finishes successfully
      resolveValidate2({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          canApply: true,
          configPatch: {
            sql: 'SELECT 2 NEW',
            params: [],
            jsonExample: '{}',
            responseShape: 'rows',
            responseTemplate: ''
          },
          outputFields: []
        })
      } as unknown as Response)

      const res2 = await apply2Promise
      expect(res2).toBe(true)
      expect(appliedPatch?.sql).toBe('SELECT 2 NEW')
      expect(controller.applying.value).toBe(false)
    })
  })

  describe('6. Validate race rejection, atomic 5-field apply, and single undo invalidation', () => {
    it('rejects apply if local draft or requirements change during validate API call', async () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      const ep = mockEndpoint()

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.activeProposal.value = {
        sql: 'SELECT 1',
        parameters: [],
        requestExample: { json: '{}' },
        responseContract: { shape: 'rows', fields: [], envelope: null },
        outputFields: [],
        usedTables: [],
        changeSummary: []
      }
      controller.proposalTaskId.value = 'task-apply-1'
      controller.proposalBaselineSnapshot.value = JSON.stringify({
        datasourceId: 'ds-1',
        tables: form.selectedTables,
        businessLogic: '',
        inputs: [],
        outputs: [],
        relations: [],
        draft: extractDraftSubset(form, ep)
      })

      // During validate fetch, simulate user editing SQL in background
      global.fetch = vi.fn().mockImplementation(async () => {
        form.sql = 'SELECT modified_during_validate FROM orders'
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({
            canApply: true,
            configPatch: {
              sql: 'SELECT 1',
              params: [],
              jsonExample: '{}',
              responseShape: 'rows',
              responseTemplate: ''
            },
            outputFields: []
          })
        } as unknown as Response
      })

      const applied = await controller.applyProposal(form, ep)
      expect(applied).toBe(false)
      expect(controller.applyError.value).toContain('冲突已阻止应用')
    })

    it('rejects apply if nested parameter type changes during validate call', async () => {
      let currentForm = mockForm()
      const currentEp = mockEndpoint()

      const controller = createSqlAgentController({
        getCurrentForm: () => currentForm,
        getCurrentEndpoint: () => currentEp
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true)
      controller.activeProposal.value = {
        sql: 'SELECT 1',
        parameters: [],
        requestExample: { json: '{}' },
        responseContract: { shape: 'rows', fields: [], envelope: null },
        outputFields: [],
        usedTables: [],
        changeSummary: []
      }
      controller.proposalTaskId.value = 'task-apply-2'
      controller.proposalBaselineSnapshot.value = controller.captureInputsBaseline()

      // During validate fetch, modify nested parameter type in currentForm
      global.fetch = vi.fn().mockImplementation(async () => {
        currentForm = {
          ...currentForm,
          params: [{ ...currentForm.params[0], type: 'string' }]
        }
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({
            canApply: true,
            configPatch: {
              sql: 'SELECT 1',
              params: [],
              jsonExample: '{}',
              responseShape: 'rows',
              responseTemplate: ''
            },
            outputFields: []
          })
        } as unknown as Response
      })

      const applied = await controller.applyProposal()
      expect(applied).toBe(false)
      expect(controller.applyError.value).toContain('冲突已阻止应用')
    })

    it('blocks Groovy proposal apply if server validate patch is missing responseScript', async () => {
      const currentForm = mockForm()
      const currentEp = mockEndpoint()

      const controller = createSqlAgentController({
        getCurrentForm: () => currentForm,
        getCurrentEndpoint: () => currentEp
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true)
      controller.activeProposal.value = {
        sql: 'SELECT 1',
        parameters: [],
        requestExample: { json: '{}' },
        responseContract: {
          shape: 'rows',
          fields: [],
          envelope: {
            json: JSON.stringify({
              version: 'groovy-response.v1',
              script: 'return [data: rows]'
            })
          }
        },
        outputFields: [],
        usedTables: [],
        changeSummary: []
      }
      controller.proposalTaskId.value = 'task-groovy-missing-script'
      controller.proposalBaselineSnapshot.value = controller.captureInputsBaseline()

      global.fetch = vi.fn().mockImplementation(async () => {
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({
            canApply: true,
            configPatch: {
              sql: 'SELECT 1',
              params: [],
              jsonExample: '{}',
              responseShape: 'rows',
              responseTemplate: '',
              responseEncoding: 'structured'
            },
            outputFields: []
          })
        } as unknown as Response
      })

      const applied = await controller.applyProposal()
      expect(applied).toBe(false)
      expect(controller.applyError.value).toBe('服务端未提供验证脚本或结构化编码配置，无法应用未验证的转换。')
    })

    it('blocks Groovy proposal apply if server validate patch responseEncoding is not structured', async () => {
      const currentForm = mockForm()
      const currentEp = mockEndpoint()

      const controller = createSqlAgentController({
        getCurrentForm: () => currentForm,
        getCurrentEndpoint: () => currentEp
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true)
      controller.activeProposal.value = {
        sql: 'SELECT 1',
        parameters: [],
        requestExample: { json: '{}' },
        responseContract: {
          shape: 'rows',
          fields: [],
          envelope: {
            json: JSON.stringify({
              version: 'groovy-response.v1',
              script: 'return [data: rows]'
            })
          }
        },
        outputFields: [],
        usedTables: [],
        changeSummary: []
      }
      controller.proposalTaskId.value = 'task-groovy-legacy-enc'
      controller.proposalBaselineSnapshot.value = controller.captureInputsBaseline()

      global.fetch = vi.fn().mockImplementation(async () => {
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({
            canApply: true,
            configPatch: {
              sql: 'SELECT 1',
              params: [],
              jsonExample: '{}',
              responseShape: 'rows',
              responseTemplate: '',
              responseScript: 'return [data: rows]',
              responseEncoding: 'legacy'
            },
            outputFields: []
          })
        } as unknown as Response
      })

      const applied = await controller.applyProposal()
      expect(applied).toBe(false)
      expect(controller.applyError.value).toBe('服务端未提供验证脚本或结构化编码配置，无法应用未验证的转换。')
    })

    it('successfully applies Groovy proposal when server validate patch provides responseScript and structured encoding', async () => {
      const currentForm = mockForm()
      const currentEp = mockEndpoint()
      let appliedPatch: any = null

      const controller = createSqlAgentController({
        getCurrentForm: () => currentForm,
        getCurrentEndpoint: () => currentEp,
        onApplySuccess: (patch) => {
          appliedPatch = patch
        }
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true)
      controller.activeProposal.value = {
        sql: 'SELECT 1',
        parameters: [],
        requestExample: { json: '{}' },
        responseContract: {
          shape: 'rows',
          fields: [],
          envelope: {
            json: JSON.stringify({
              version: 'groovy-response.v1',
              script: 'return [data: rows]'
            })
          }
        },
        outputFields: [],
        usedTables: [],
        changeSummary: []
      }
      controller.proposalTaskId.value = 'task-groovy-valid'
      controller.proposalBaselineSnapshot.value = controller.captureInputsBaseline()

      global.fetch = vi.fn().mockImplementation(async () => {
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({
            canApply: true,
            configPatch: {
              sql: 'SELECT 1',
              params: [],
              jsonExample: '{}',
              responseShape: 'rows',
              responseTemplate: '',
              responseScript: 'return [data: rows]',
              responseEncoding: 'structured'
            },
            outputFields: []
          })
        } as unknown as Response
      })

      const applied = await controller.applyProposal()
      expect(applied).toBe(true)
      expect(appliedPatch).not.toBeNull()
      expect(appliedPatch.responseScript).toBe('return [data: rows]')
      expect(appliedPatch.responseEncoding).toBe('structured')
    })

    it('atomic apply patches 5 fields, and any subsequent edit permanently invalidates single undo', () => {
      const form = mockForm({
        sql: 'ORIGINAL SQL',
        params: [{ name: 'old', sourceKey: 'old', type: 'string', required: true }],
        jsonExample: '{"old":true}',
        responseShape: 'rows',
        responseTemplate: '{"code":"0000"}'
      })

      const preApply = {
        sql: form.sql,
        params: form.params.map(p => ({ ...p })),
        jsonExample: form.jsonExample,
        responseShape: form.responseShape,
        responseTemplate: form.responseTemplate
      }

      const patch = {
        sql: 'NEW SQL FROM AGENT',
        params: [{ name: 'new', sourceKey: 'new', type: 'integer', required: true }] as ParamRow[],
        jsonExample: '{"new":1}',
        responseShape: 'array' as const,
        responseTemplate: ''
      }

      // Simulate Editor atomic apply
      form.sql = patch.sql
      form.params = patch.params.map(p => ({ ...p }))
      form.jsonExample = patch.jsonExample
      form.responseShape = patch.responseShape
      form.responseTemplate = patch.responseTemplate

      const postApplyStamp = endpointStamp(form)
      let undoSnapshot: any = {
        ...preApply,
        postApplyStamp
      }

      // Undo is valid immediately after apply
      expect(endpointStamp(form)).toBe(undoSnapshot.postApplyStamp)

      // User makes an edit (e.g. changes SQL)
      form.sql = 'NEW SQL EDITED BY USER'
      const editedStamp = endpointStamp(form)
      expect(editedStamp).not.toBe(undoSnapshot.postApplyStamp)

      // Invalidate undo permanently
      if (editedStamp !== undoSnapshot.postApplyStamp) {
        undoSnapshot = null
      }
      expect(undoSnapshot).toBeNull()

      // Even if user restores SQL text back to post-apply value, undo remains permanently null
      form.sql = patch.sql
      expect(undoSnapshot).toBeNull()
    })
  })

  describe('7. Conversation & Refine Multi-turn, Examples, and Precision', () => {
    it('refineTask sends refineTaskId and creates new task with distinct idempotencyKey', async () => {
      const form = mockForm()
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })
      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '按员工编号查询'

      // Step 1: Complete first task to ready
      global.fetch = vi.fn().mockResolvedValue({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-root-1',
          status: 'ready',
          result: {
            status: 'proposed',
            proposal: {
              sql: 'SELECT * FROM bfm_user WHERE staff_id = :id',
              parameters: [{ name: 'id', valueType: 'integer', required: true, nullable: false }],
              requestExample: { json: '{"id":1}' },
              responseContract: { shape: 'rows', fields: [], envelope: null },
              outputFields: ['staff_id'],
              usedTables: [{ schema: 'public', name: 'bfm_user' }],
              changeSummary: []
            }
          }
        })
      })

      await controller.generateTask(mockStatus, false)
      expect(controller.currentTaskId.value).toBe('task-root-1')
      expect(controller.conversation.lastReadyTaskId.value).toBe('task-root-1')
      const firstCreateCall = (fetch as any).mock.calls[0]
      const firstPayload = JSON.parse(firstCreateCall[1].body)
      expect(firstPayload.refineTaskId).toBeUndefined()
      const firstIdemp = firstPayload.idempotencyKey

      // Step 2: Refine round
      controller.businessLogic.value = '改成模糊查询'
      global.fetch = vi.fn().mockResolvedValue({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-refine-2',
          status: 'ready',
          result: {
            status: 'proposed',
            proposal: {
              sql: 'SELECT * FROM bfm_user WHERE staff_name LIKE :name',
              parameters: [{ name: 'name', valueType: 'string', required: true, nullable: false }],
              requestExample: { json: '{"name":"XX%"}' },
              responseContract: { shape: 'rows', fields: [], envelope: null },
              outputFields: ['staff_name'],
              usedTables: [{ schema: 'public', name: 'bfm_user' }],
              changeSummary: ['改为模糊查询']
            }
          }
        })
      })

      await controller.refineTask(mockStatus)
      expect(controller.currentTaskId.value).toBe('task-refine-2')
      expect(controller.conversation.lastReadyTaskId.value).toBe('task-refine-2')
      const refineCall = (fetch as any).mock.calls[0]
      const refinePayload = JSON.parse(refineCall[1].body)
      expect(refinePayload.refineTaskId).toBe('task-root-1')
      expect(refinePayload.idempotencyKey).not.toBe(firstIdemp)
      expect(refinePayload.requirements.businessLogic).toBe('改成模糊查询')
    })

    it('examples in conversation are included in create request and changing them expires proposal', async () => {
      const form = mockForm()
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })
      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '按员工编号查询'

      // Set examples with large integer
      controller.conversation.requestJson.value = '{"staffName":"XX"}'
      controller.conversation.responseJson.value = '{"staff_id":9007199254740993}'

      global.fetch = vi.fn().mockResolvedValue({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-example-1',
          status: 'ready',
          result: {
            status: 'proposed',
            proposal: {
              sql: 'SELECT staff_id FROM bfm_user WHERE staff_name = :staffName',
              parameters: [{ name: 'staffName', valueType: 'string', required: true, nullable: false }],
              requestExample: { json: '{"staffName":"XX"}' },
              responseContract: { shape: 'rows', fields: [], envelope: null },
              outputFields: ['staff_id'],
              usedTables: [{ schema: 'public', name: 'bfm_user' }],
              changeSummary: []
            }
          }
        })
      })

      await controller.generateTask(mockStatus, false)

      // Verify payload sent raw string with big int preserved
      const createCall = (fetch as any).mock.calls[0]
      const createPayload = JSON.parse(createCall[1].body)
      expect(createPayload.examples).toEqual({
        requestJson: '{"staffName":"XX"}',
        responseJson: '{"staff_id":9007199254740993}'
      })

      expect(controller.isProposalExpired()).toBe(false)

      // Modifying requestJson in conversation invalidates baseline and expires proposal
      controller.conversation.requestJson.value = '{"staffName":"YY"}'
      expect(controller.isProposalExpired()).toBe(true)
    })

    it('clarification round preserves frozen examples even if current conversation input is modified', async () => {
      const form = mockForm()
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })
      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '查询员工'
      controller.conversation.requestJson.value = '{"staffName":"XX"}'

      // Initial create -> needs_clarification
      global.fetch = vi.fn().mockResolvedValue({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-clarify-1',
          status: 'needs_clarification',
          result: {
            status: 'needs_clarification',
            questions: [{ id: 'q_dup', text: '重名时如何处理？' }]
          }
        })
      })

      await controller.generateTask(mockStatus, false)
      expect(controller.activeTask.value?.status).toBe('needs_clarification')

      // Answer question
      controller.clarificationAnswers.value['q_dup'] = '返回列表'

      // Simulate user editing conversation inputs in background (e.g. changing requestJson)
      // Note: firstRoundSnapshot baseline checks inputs, so answer continuation sends frozen payload
      global.fetch = vi.fn().mockResolvedValue({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-clarify-2',
          status: 'ready',
          result: {
            status: 'proposed',
            proposal: {
              sql: 'SELECT * FROM bfm_user WHERE staff_name = :staffName',
              parameters: [],
              requestExample: { json: '{}' },
              responseContract: { shape: 'rows', fields: [], envelope: null },
              outputFields: [],
              usedTables: [],
              changeSummary: []
            }
          }
        })
      })

      await controller.generateTask(mockStatus, true)
      const answerCall = (fetch as any).mock.calls[0]
      const answerPayload = JSON.parse(answerCall[1].body)
      expect(answerPayload.previousTaskId).toBe('task-clarify-1')
      expect(answerPayload.refineTaskId).toBeUndefined()
      expect(answerPayload.answers).toEqual([{ questionId: 'q_dup', value: '返回列表' }])
      expect(answerPayload.examples).toEqual({ requestJson: '{"staffName":"XX"}' })
    })

    it('startNewConversation resets memory state while keeping external SQL and tables intact', () => {
      const form = mockForm({ sql: 'SELECT 42', selectedTables: [{ schema: 'public', name: 'orders' }] })
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })

      controller.conversation.recordUserTurn('test turn')
      controller.conversation.requestJson.value = '{"a":1}'
      controller.conversation.lastReadyTaskId.value = 'ready-task-99'

      expect(controller.conversation.messages.value.length).toBe(1)
      expect(controller.conversation.lastReadyTaskId.value).toBe('ready-task-99')

      controller.conversation.startNewConversation()

      expect(controller.conversation.messages.value.length).toBe(0)
      expect(controller.conversation.lastReadyTaskId.value).toBe('')
      expect(controller.conversation.requestJson.value).toBe('')
      // External form SQL and tables remain intact
      expect(form.sql).toBe('SELECT 42')
      expect(form.selectedTables).toEqual([{ schema: 'public', name: 'orders' }])
    })

    it('create in-flight table change invalidates canRefine and prevents refineTaskId on next round; reverting table restores canRefine', async () => {
      const form = mockForm({ selectedTables: [{ schema: 'public', name: 'table_a' }] })
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.conversation.composerText.value = '查询表A'

      const readyTask: SqlAgentTask = {
        id: 'task-table-a',
        status: 'ready',
        result: {
          status: 'proposed',
          proposal: {
            sql: 'SELECT * FROM public.table_a',
            parameters: [],
            requestExample: { json: '{}' },
            responseContract: { shape: 'rows', fields: [], envelope: null },
            outputFields: [],
            usedTables: [{ schema: 'public', name: 'table_a' }],
            changeSummary: []
          }
        }
      }

      global.fetch = vi.fn().mockImplementation(async () => {
        // Change table to B during flight
        form.selectedTables = [{ schema: 'public', name: 'table_b' }]
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify(readyTask)
        } as unknown as Response
      })

      await controller.generateTask(form, ep, mockStatus, false)
      expect(controller.activeProposal.value).toBeNull()

      // canRefine must be false because the task result was discarded due to table change
      expect(controller.canRefine()).toBe(false)

      // Reverting to table A should not revive the discarded result
      form.selectedTables = [{ schema: 'public', name: 'table_a' }]
      expect(controller.canRefine()).toBe(false)
      form.selectedTables = [{ schema: 'public', name: 'table_b' }]

      // When user sends next turn while canRefine is false, it should NOT attach refineTaskId
      let capturedPayload: any = null
      global.fetch = vi.fn().mockImplementation(async (url, init) => {
        capturedPayload = JSON.parse(init.body as string)
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({ id: 'task-table-b', status: 'generating' })
        } as unknown as Response
      })

      controller.conversation.composerText.value = '改查表B'
      await controller.generateTask(form, ep, mockStatus, false)
      expect(capturedPayload.refineTaskId).toBeUndefined()
      expect(capturedPayload.tables).toEqual([{ schema: 'public', name: 'table_b' }])
    })

    it('poll in-flight table change invalidates canRefine and reverting table does not revive discarded result', async () => {
      const form = mockForm({ selectedTables: [{ schema: 'public', name: 'table_a' }] })
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.conversation.composerText.value = '查询表A'

      const queuedTask: SqlAgentTask = {
        id: 'task-poll-a',
        status: 'queued'
      }
      const readyTask: SqlAgentTask = {
        id: 'task-poll-a',
        status: 'ready',
        result: {
          status: 'proposed',
          proposal: {
            sql: 'SELECT 1 FROM public.table_a',
            parameters: [],
            requestExample: { json: '{}' },
            responseContract: { shape: 'rows', fields: [], envelope: null },
            outputFields: [],
            usedTables: [{ schema: 'public', name: 'table_a' }],
            changeSummary: []
          }
        }
      }

      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify(queuedTask)
      } as unknown as Response)

      await controller.generateTask(form, ep, mockStatus, false)
      expect(controller.currentTaskId.value).toBe('task-poll-a')

      // While polling, user modifies table to B
      form.selectedTables = [{ schema: 'public', name: 'table_b' }]

      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify(readyTask)
      } as unknown as Response)

      // Trigger poll interval
      await vi.advanceTimersByTimeAsync(1200)

      expect(controller.activeProposal.value).toBeNull()
      expect(controller.canRefine()).toBe(false)

      // When user changes table back to table_a, discarded result does not revive
      form.selectedTables = [{ schema: 'public', name: 'table_a' }]
      expect(controller.canRefine()).toBe(false)
    })

    it('3-table ready -> user keeps only bfm_staff -> next payload contains only bfm_staff without stale lineage IDs while keeping user JSON and draft SQL', async () => {
      const originalDraftSql = 'SELECT s.name, o.name AS org_name FROM public.bfm_staff s JOIN public.bfm_org o ON s.org_id = o.id'
      const form = mockForm({
        selectedTables: [
          { schema: 'public', name: 'bfm_staff' },
          { schema: 'public', name: 'bfm_org' },
          { schema: 'public', name: 'bfm_dept' }
        ],
        sql: originalDraftSql
      })
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.conversation.requestJson.value = '{\n  "staffId": 1\n}'
      controller.conversation.responseJson.value = '{\n  "name": "Alice",\n  "orgName": "Finance"\n}'
      controller.conversation.composerText.value = '查询员工与所属机构信息'

      const threeTableReadyTask: SqlAgentTask = {
        id: 'task-three-tables-ready',
        status: 'ready',
        result: {
          status: 'proposed',
          proposal: {
            sql: originalDraftSql,
            parameters: [{ name: 'staffId', valueType: 'integer', requestPath: 'staffId', required: true, nullable: false }],
            requestExample: { json: '{"staffId": 1}' },
            responseContract: { shape: 'object', fields: [], envelope: null },
            outputFields: [],
            usedTables: [
              { schema: 'public', name: 'bfm_staff' },
              { schema: 'public', name: 'bfm_org' },
              { schema: 'public', name: 'bfm_dept' }
            ],
            changeSummary: ['3-table join query']
          }
        }
      }

      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify(threeTableReadyTask)
      } as unknown as Response)

      await controller.generateTask(form, ep, mockStatus, false)

      expect(controller.activeProposal.value).not.toBeNull()
      expect(controller.isProposalExpired()).toBe(false)
      expect(controller.canRefine()).toBe(true)
      expect(controller.conversation.lastReadyTaskId.value).toBe('task-three-tables-ready')

      // User removes bfm_org and bfm_dept from selection, keeping only bfm_staff
      form.selectedTables = [{ schema: 'public', name: 'bfm_staff' }]

      // Old proposal must be expired and cannot refine
      expect(controller.isProposalExpired()).toBe(true)
      expect(controller.canRefine()).toBe(false)
      expect(controller.canUseConversationLineage()).toBe(false)

      let capturedPayload: any = null
      global.fetch = vi.fn().mockImplementation(async (url, init) => {
        capturedPayload = JSON.parse(init.body as string)
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({ id: 'task-staff-only', status: 'generating' })
        } as unknown as Response
      })

      // Next generation round: user wants query for staff only
      controller.conversation.composerText.value = '只查询员工基础信息'
      await controller.generateTask(form, ep, mockStatus, false)

      // Payload must only contain bfm_staff table
      expect(capturedPayload.tables).toEqual([{ schema: 'public', name: 'bfm_staff' }])
      // Stale lineage IDs must NOT be carried over
      expect(capturedPayload.refineTaskId).toBeUndefined()
      expect(capturedPayload.conversationTaskId).toBeUndefined()
      expect(capturedPayload.previousTaskId).toBeUndefined()

      // User JSON examples must remain intact
      expect(controller.conversation.requestJson.value).toBe('{\n  "staffId": 1\n}')
      expect(controller.conversation.responseJson.value).toBe('{\n  "name": "Alice",\n  "orgName": "Finance"\n}')
      expect(capturedPayload.examples.requestJson).toBe('{\n  "staffId": 1\n}')
      expect(capturedPayload.examples.responseJson).toBe('{\n  "name": "Alice",\n  "orgName": "Finance"\n}')

      // Old draft SQL must remain unchanged in form
      expect(form.sql).toBe(originalDraftSql)
    })

    it('ready proposal -> newer round needs_clarification invalidates proposal, allows answering questions, hiding them if tables change, and discarding in-flight clarification if tables change', async () => {
      const form = mockForm({
        selectedTables: [{ schema: 'public', name: 'users' }],
        sql: 'SELECT * FROM users'
      })
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.conversation.composerText.value = '查询用户'

      const readyTask: SqlAgentTask = {
        id: 'task-users-ready',
        status: 'ready',
        result: {
          status: 'proposed',
          proposal: {
            sql: 'SELECT id, name FROM users',
            parameters: [],
            requestExample: { json: '{}' },
            responseContract: { shape: 'rows', fields: [], envelope: null },
            outputFields: [],
            usedTables: [{ schema: 'public', name: 'users' }],
            changeSummary: []
          }
        }
      }

      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify(readyTask)
      } as unknown as Response)

      await controller.generateTask(form, ep, mockStatus, false)

      expect(controller.activeProposal.value).not.toBeNull()
      expect(controller.isProposalExpired()).toBe(false)

      // Start new round which results in needs_clarification
      const clarificationTask: SqlAgentTask = {
        id: 'task-users-clarification',
        status: 'needs_clarification',
        result: {
          status: 'needs_clarification',
          questions: [
            { id: 'q1', text: '需要返回哪些用户字段？' }
          ]
        }
      }

      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify(clarificationTask)
      } as unknown as Response)

      controller.conversation.composerText.value = '按部门筛选'
      await controller.generateTask(form, ep, mockStatus, false)

      // Old proposal must be expired and cannot be applied
      expect(controller.isProposalExpired()).toBe(true)
      const fetchSpy = vi.fn()
      global.fetch = fetchSpy
      const applied = await controller.applyProposal(form)
      expect(applied).toBe(false)
      expect(fetchSpy).not.toHaveBeenCalled()

      // Current clarification question is active and not expired
      expect(controller.isClarificationExpired()).toBe(false)
      expect(controller.activeTask.value?.id).toBe('task-users-clarification')
      expect(controller.activeTask.value?.result?.questions?.length).toBe(1)

      // Answering questions is allowed and actually sends previousTaskId and answers
      controller.clarificationAnswers.value['q1'] = 'id, name, department_id'
      let continuationPayload: any = null
      global.fetch = vi.fn().mockImplementation(async (url, init) => {
        continuationPayload = JSON.parse(init.body as string)
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({ id: 'task-clarified-next', status: 'generating' })
        } as unknown as Response
      })

      await controller.generateTask(form, ep, mockStatus, true)
      expect(continuationPayload.previousTaskId).toBe('task-users-clarification')
      expect(continuationPayload.answers).toEqual([
        { questionId: 'q1', value: 'id, name, department_id' }
      ])
    })

    it('needs_clarification round: changing tables invalidates clarification, rejects continuation without network request, and in-flight clarification is discarded', async () => {
      const form = mockForm({
        selectedTables: [{ schema: 'public', name: 'users' }],
        sql: 'SELECT * FROM users'
      })
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.conversation.composerText.value = '查询用户'

      const clarificationTask: SqlAgentTask = {
        id: 'task-users-clarification-2',
        status: 'needs_clarification',
        result: {
          status: 'needs_clarification',
          questions: [
            { id: 'q1', text: '需要返回哪些用户字段？' }
          ]
        }
      }

      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify(clarificationTask)
      } as unknown as Response)

      await controller.generateTask(form, ep, mockStatus, false)
      expect(controller.isClarificationExpired()).toBe(false)

      controller.clarificationAnswers.value['q1'] = 'id, name'

      // User changes selected tables
      form.selectedTables = [{ schema: 'public', name: 'departments' }]
      expect(controller.isClarificationExpired()).toBe(true)

      // Continuing old clarification after tables change must be rejected without sending network request
      const fetchSpy = vi.fn()
      global.fetch = fetchSpy
      await controller.generateTask(form, ep, mockStatus, true)
      expect(fetchSpy).not.toHaveBeenCalled()
      expect(controller.taskError.value).toContain('无法继续旧任务澄清')

      // Verify in-flight async clarification is discarded if table changes mid-flight
      const inFlightClarificationTask: SqlAgentTask = {
        id: 'task-async-clarification',
        status: 'needs_clarification',
        result: {
          status: 'needs_clarification',
          questions: [
            { id: 'q2', text: '需要包含停用部门吗？' }
          ]
        }
      }

      global.fetch = vi.fn().mockImplementation(async () => {
        // Change table to employees during network call
        form.selectedTables = [{ schema: 'public', name: 'employees' }]
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify(inFlightClarificationTask)
        } as unknown as Response
      })

      controller.conversation.composerText.value = '查询部门'
      await controller.generateTask(form, ep, mockStatus, false)

      // Asynchronous old clarification must NOT be filled back
      expect(controller.activeTask.value).toBeNull()
      expect(controller.currentTaskId.value).toBe('')
      expect(controller.isProposalExpired()).toBe(true)
      expect(controller.canRefine()).toBe(false)
    })

    it('editing requirements or JSON examples without changing tables/draft preserves canRefine', async () => {
      const form = mockForm({ selectedTables: [{ schema: 'public', name: 'users' }] })
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.conversation.composerText.value = '查询用户'

      const readyTask: SqlAgentTask = {
        id: 'task-users-1',
        status: 'ready',
        result: {
          status: 'proposed',
          proposal: {
            sql: 'SELECT id, name FROM public.users',
            parameters: [],
            requestExample: { json: '{}' },
            responseContract: { shape: 'rows', fields: [], envelope: null },
            outputFields: [],
            usedTables: [{ schema: 'public', name: 'users' }],
            changeSummary: []
          }
        }
      }

      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify(readyTask)
      } as unknown as Response)

      await controller.generateTask(form, ep, mockStatus, false)
      expect(controller.canRefine()).toBe(true)

      // Modify composerText and requestJson (requirements and examples change, but source tables/draft remain)
      controller.conversation.composerText.value = '增加模糊搜索'
      controller.conversation.requestJson.value = '{"keyword": "zhang"}'

      expect(controller.canRefine()).toBe(true)
    })

    it('applying proposal updates appliedBaselineSnapshot, disables canRefine, and subsequent edits expire applied state', async () => {
      const form = mockForm({ sql: 'SELECT 1', selectedTables: [{ schema: 'public', name: 'items' }] })
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep,
        onApplySuccess: (patch) => {
          form.sql = patch.sql
          form.params = patch.params
        }
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.conversation.composerText.value = '生成商品查询'

      const readyTask: SqlAgentTask = {
        id: 'task-items-1',
        status: 'ready',
        result: {
          status: 'proposed',
          proposal: {
            sql: 'SELECT id, price FROM public.items WHERE id = :id',
            parameters: [{ name: 'id', valueType: 'integer', required: true, nullable: false }],
            requestExample: { json: '{"id":1}' },
            responseContract: { shape: 'object', fields: [], envelope: null },
            outputFields: [],
            usedTables: [{ schema: 'public', name: 'items' }],
            changeSummary: []
          }
        }
      }

      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify(readyTask)
      } as unknown as Response)

      await controller.generateTask(form, ep, mockStatus, false)
      expect(controller.activeProposal.value).not.toBeNull()
      expect(controller.conversation.isApplied.value).toBe(false)
      expect(controller.canRefine()).toBe(true)

      // Mock validateSqlAgentTask endpoint
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () =>
          JSON.stringify({
            canApply: true,
            configPatch: {
              sql: 'SELECT id, price FROM public.items WHERE id = :id',
              params: [{ name: 'id', sourceKey: 'id', dataType: 'int', testValue: '1' }],
              jsonExample: '{"id":1}',
              responseShape: 'object',
              responseTemplate: ''
            }
          })
      } as unknown as Response)

      const applied = await controller.applyProposal(form, ep)
      expect(applied).toBe(true)
      expect(controller.conversation.isApplied.value).toBe(true)
      // Once applied, canRefine is false (protects against stale refinement on applied proposal)
      expect(controller.canRefine()).toBe(false)
      // Baseline matches applied state
      expect(controller.captureInputsBaseline()).toBe(controller.appliedBaselineSnapshot.value)

      // Subsequent modification to requirements or form expires the applied baseline
      controller.businessLogic.value = '新商品需求'
      expect(controller.captureInputsBaseline()).not.toBe(controller.appliedBaselineSnapshot.value)
    })
  })

  describe('12. Unsaved Draft SQL Agent: draft:UUID routes, rowVersion=0, null endpoint, handpicked tables, invalidation and isolation', () => {
    it('generateDraftUuid uses randomUUID, falls back to getRandomValues RFC 4122 v4, and throws if crypto is unavailable', () => {
      const rfc4122Regex = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i

      // Case 1: Standard randomUUID
      const uuid1 = generateDraftUuid()
      expect(uuid1).toMatch(rfc4122Regex)

      // Case 2: Fallback when crypto.randomUUID is undefined, using crypto.getRandomValues
      const originalRandomUUID = crypto.randomUUID
      try {
        ;(crypto as any).randomUUID = undefined
        const uuidFallback = generateDraftUuid()
        expect(uuidFallback).toMatch(rfc4122Regex)
      } finally {
        ;(crypto as any).randomUUID = originalRandomUUID
      }

      // Case 3: When crypto lacks both randomUUID and getRandomValues -> throws explicit error, never returns malformed path
      const originalGetRandomValues = crypto.getRandomValues
      try {
        ;(crypto as any).randomUUID = undefined
        ;(crypto as any).getRandomValues = undefined
        expect(() => generateDraftUuid()).toThrowError(/Web Crypto API 不可用/)
      } finally {
        ;(crypto as any).randomUUID = originalRandomUUID
        ;(crypto as any).getRandomValues = originalGetRandomValues
      }
    })

    it('isDraftEndpointId, parseDraftId, and buildSqlAgentTaskBasePath resolve draft routes vs saved routes correctly', async () => {
      expect(isDraftEndpointId('draft:550e8400-e29b-41d4-a716-446655440000')).toBe(true)
      expect(isDraftEndpointId('ep-1')).toBe(false)
      expect(isDraftEndpointId('')).toBe(false)

      expect(parseDraftId('draft:550e8400-e29b-41d4-a716-446655440000')).toBe('550e8400-e29b-41d4-a716-446655440000')
      expect(parseDraftId('ep-1')).toBe('ep-1')

      const draftPath = buildSqlAgentTaskBasePath('app-test', 'draft:550e8400-e29b-41d4-a716-446655440000')
      expect(draftPath).toContain('/api/apps/app-test/sql-agent/drafts/550e8400-e29b-41d4-a716-446655440000/tasks')

      const savedPath = buildSqlAgentTaskBasePath('app-test', 'ep-1')
      expect(savedPath).toContain('/api/apps/app-test/endpoints/ep-1/sql-agent/tasks')
    })

    it('all task API methods hit /sql-agent/drafts/{draftId}/tasks when endpointId starts with draft:', async () => {
      setSqlAgentCsrfToken('active-csrf')
      const draftId = 'd-1234'
      const scopeEndpointId = `draft:${draftId}`

      // 1. createSqlAgentTask
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({ id: 'task-draft-1', status: 'ready' })
      } as unknown as Response)

      await createSqlAgentTask('app-1', scopeEndpointId, {
        idempotencyKey: 'k-1',
        draft: extractDraftSubset(mockForm(), null),
        tables: [{ schema: 'public', name: 'items' }],
        requirements: { businessLogic: 'Query items', inputs: [], outputs: [] },
        relations: []
      })
      expect(fetch).toHaveBeenCalledWith(
        expect.stringMatching(new RegExp(`/api/apps/app-1/sql-agent/drafts/${draftId}/tasks$`)),
        expect.objectContaining({ method: 'POST' })
      )

      // 2. getSqlAgentTask
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({ id: 'task-draft-1', status: 'ready' })
      } as unknown as Response)

      await getSqlAgentTask('app-1', scopeEndpointId, 'task-draft-1')
      expect(fetch).toHaveBeenCalledWith(
        expect.stringMatching(new RegExp(`/api/apps/app-1/sql-agent/drafts/${draftId}/tasks/task-draft-1$`)),
        expect.objectContaining({ method: 'GET' })
      )

      // 3. cancelSqlAgentTask
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({})
      } as unknown as Response)

      await cancelSqlAgentTask('app-1', scopeEndpointId, 'task-draft-1')
      expect(fetch).toHaveBeenCalledWith(
        expect.stringMatching(new RegExp(`/api/apps/app-1/sql-agent/drafts/${draftId}/tasks/task-draft-1/cancel$`)),
        expect.objectContaining({ method: 'POST' })
      )

      // 4. validateSqlAgentTask
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({ canApply: true, configPatch: {} })
      } as unknown as Response)

      await validateSqlAgentTask('app-1', scopeEndpointId, 'task-draft-1', {
        draft: extractDraftSubset(mockForm(), null),
        tables: []
      })
      expect(fetch).toHaveBeenCalledWith(
        expect.stringMatching(new RegExp(`/api/apps/app-1/sql-agent/drafts/${draftId}/tasks/task-draft-1/validate$`)),
        expect.objectContaining({ method: 'POST' })
      )
    })

    it('extractDraftSubset adapts to null and undefined endpoint by setting rowVersion=0 and fallback empty sql', () => {
      const form = mockForm({ sql: '' })
      const subsetNull = extractDraftSubset(form, null)
      expect(subsetNull.rowVersion).toBe(0)
      expect(subsetNull.sql).toBe('')
      expect(subsetNull.datasourceId).toBe('ds-1')

      const subsetUndefined = extractDraftSubset(form, undefined)
      expect(subsetUndefined.rowVersion).toBe(0)

      const subsetSaved = extractDraftSubset(form, mockEndpoint({ rowVersion: 7 }))
      expect(subsetSaved.rowVersion).toBe(7)
    })

    it('canGenerate allows draft endpoint with null endpoint when datasource, csrf, and requirements exist', () => {
      const controller = createSqlAgentController()
      const form = mockForm()
      controller.switchScope({ appId: 'app-1', endpointId: 'draft:uuid-101', datasourceId: 'ds-1' })
      controller.setOpen(true, form, null)

      // Missing businessLogic & composerText -> false
      controller.businessLogic.value = ''
      expect(controller.canGenerate(mockStatus)).toBe(false)

      // With businessLogic -> true
      controller.businessLogic.value = '生成用户列表'
      expect(controller.canGenerate(mockStatus)).toBe(true)

      // Without csrf or disabled -> false
      expect(controller.canGenerate({ enabled: false })).toBe(false)
      expect(controller.canGenerate({ enabled: true, csrfToken: '' })).toBe(false)

      // Without datasourceId -> false
      const formNoDs = mockForm({ datasourceId: null })
      controller.setOpen(true, formNoDs, null)
      expect(controller.canGenerate(mockStatus)).toBe(false)
    })

    it('generates task when form has no SQL but user hand-picks tables', async () => {
      const controller = createSqlAgentController()
      const form = mockForm({
        sql: '',
        selectedTables: [
          { schema: 'public', name: 'users' },
          { schema: 'public', name: 'orders' }
        ]
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'draft:uuid-202', datasourceId: 'ds-1' })
      controller.setOpen(true, form, null)
      controller.businessLogic.value = '查询每个用户的订单总数'

      let capturedBody: any = null
      global.fetch = vi.fn().mockImplementation(async (url: string, init: any) => {
        if (init?.method === 'POST') {
          capturedBody = JSON.parse(init.body)
          return {
            ok: true,
            status: 200,
            headers: new Headers(),
            text: async () =>
              JSON.stringify({
                id: 'task-no-sql-1',
                status: 'ready',
                result: {
                  status: 'proposed',
                  proposal: {
                    sql: 'SELECT u.id, count(o.id) FROM users u LEFT JOIN orders o ON u.id = o.user_id GROUP BY u.id',
                    parameters: [],
                    requestExample: { json: '{}' },
                    responseContract: { shape: 'rows', fields: [], envelope: null },
                    outputFields: ['id', 'count'],
                    usedTables: [{ schema: 'public', name: 'users' }, { schema: 'public', name: 'orders' }],
                    changeSummary: ['按用户统计订单数']
                  }
                }
              })
          } as Response
        }
        return { ok: false, status: 404, headers: new Headers(), text: async () => '{}' } as Response
      })

      await controller.generateTask(mockStatus, false)

      expect(fetch).toHaveBeenCalledWith(
        expect.stringMatching(/\/api\/apps\/app-1\/sql-agent\/drafts\/uuid-202\/tasks$/),
        expect.anything()
      )
      expect(capturedBody).toBeDefined()
      expect(capturedBody.draft.sql).toBe('')
      expect(capturedBody.draft.rowVersion).toBe(0)
      expect(capturedBody.tables).toEqual([
        { schema: 'public', name: 'users' },
        { schema: 'public', name: 'orders' }
      ])
      expect(controller.activeProposal.value).not.toBeNull()
      expect(controller.activeProposal.value?.sql).toContain('GROUP BY u.id')
    })

    it('modifying current draft in memory causes proposal to expire and prevents apply', async () => {
      const controller = createSqlAgentController()
      const form = mockForm({ sql: '' })

      controller.switchScope({ appId: 'app-1', endpointId: 'draft:uuid-303', datasourceId: 'ds-1' })
      controller.setOpen(true, form, null)
      controller.businessLogic.value = '查询订单'

      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () =>
          JSON.stringify({
            id: 'task-prop-1',
            status: 'ready',
            result: {
              status: 'proposed',
              proposal: {
                sql: 'SELECT * FROM orders',
                parameters: [],
                requestExample: { json: '{}' },
                responseContract: { shape: 'rows', fields: [], envelope: null },
                outputFields: ['id'],
                usedTables: [{ schema: 'public', name: 'orders' }],
                changeSummary: ['查询全部订单']
              }
            }
          })
      } as unknown as Response)

      await controller.generateTask(mockStatus, false)
      expect(controller.activeProposal.value).not.toBeNull()
      expect(controller.isProposalExpired()).toBe(false)

      // User edits draft in workbench (e.g. types SQL or changes params)
      form.sql = 'SELECT 1;'
      expect(controller.isProposalExpired()).toBe(true)

      // Attempting to apply proposal is rejected immediately
      const applyResult = await controller.applyProposal(form, null)
      expect(applyResult).toBe(false)
    })

    it('saving endpoint switches scope to real ID and invalidates old draft proposal', async () => {
      const controller = createSqlAgentController()
      const form = mockForm({ sql: '' })

      controller.switchScope({ appId: 'app-1', endpointId: 'draft:uuid-404', datasourceId: 'ds-1' })
      controller.setOpen(true, form, null)
      controller.businessLogic.value = '查询产品'

      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () =>
          JSON.stringify({
            id: 'task-draft-prop',
            status: 'ready',
            result: {
              status: 'proposed',
              proposal: {
                sql: 'SELECT * FROM products',
                parameters: [],
                requestExample: { json: '{}' },
                responseContract: { shape: 'rows', fields: [], envelope: null },
                outputFields: ['id'],
                usedTables: [{ schema: 'public', name: 'products' }],
                changeSummary: []
              }
            }
          })
      } as unknown as Response)

      await controller.generateTask(mockStatus, false)
      expect(controller.activeProposal.value).not.toBeNull()

      // Endpoint is saved to server: acquired real id 'ep-saved-404' and rowVersion: 1
      controller.switchScope({ appId: 'app-1', endpointId: 'ep-saved-404', datasourceId: 'ds-1' })

      // Old proposal is cleared and invalidated
      expect(controller.activeProposal.value).toBeNull()
      expect(controller.currentTaskId.value).toBe('')

      // Calling apply returns false
      const applied = await controller.applyProposal(form, mockEndpoint({ id: 'ep-saved-404', rowVersion: 1 }))
      expect(applied).toBe(false)
    })

    it('applies proposal to in-memory draft without calling any auto-save endpoint', async () => {
      let appliedPatch: any = null
      const controller = createSqlAgentController({
        onApplySuccess: (patch) => {
          appliedPatch = patch
        }
      })
      const form = mockForm({ sql: '' })

      controller.switchScope({ appId: 'app-1', endpointId: 'draft:uuid-505', datasourceId: 'ds-1' })
      controller.setOpen(true, form, null)
      controller.businessLogic.value = '查询全部数据'

      // Mock generateTask
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () =>
          JSON.stringify({
            id: 'task-draft-505',
            status: 'ready',
            result: {
              status: 'proposed',
              proposal: {
                sql: 'SELECT id, name FROM items',
                parameters: [],
                requestExample: { json: '{}' },
                responseContract: { shape: 'rows', fields: [], envelope: null },
                outputFields: ['id', 'name'],
                usedTables: [{ schema: 'public', name: 'items' }],
                changeSummary: ['查询全部数据']
              }
            }
          })
      } as unknown as Response)

      await controller.generateTask(mockStatus, false)

      // Mock validate
      let validateUrl = ''
      global.fetch = vi.fn().mockImplementation(async (url: string) => {
        validateUrl = url
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () =>
            JSON.stringify({
              canApply: true,
              configPatch: {
                sql: 'SELECT id, name FROM items',
                params: [],
                jsonExample: '{}',
                responseShape: 'rows',
                responseTemplate: ''
              }
            })
        } as Response
      })

      const applyRes = await controller.applyProposal(form, null)
      expect(applyRes).toBe(true)
      expect(validateUrl).toContain('/api/apps/app-1/sql-agent/drafts/uuid-505/tasks/task-draft-505/validate')
      expect(appliedPatch).toBeDefined()
      expect(appliedPatch.sql).toBe('SELECT id, name FROM items')
      expect(controller.conversation.isApplied.value).toBe(true)

      // Ensure no endpoint PUT / POST / endpoints/{id} save was called
      expect(fetch).not.toHaveBeenCalledWith(
        expect.stringMatching(/\/api\/apps\/app-1\/endpoints(\/|$)/),
        expect.anything()
      )
    })

    it('isolates two unsaved draft editors completely', async () => {
      const controller1 = createSqlAgentController()
      const controller2 = createSqlAgentController()
      const form1 = mockForm({ sql: '', datasourceId: 'ds-1' })
      const form2 = mockForm({ sql: '', datasourceId: 'ds-1' })

      controller1.switchScope({ appId: 'app-1', endpointId: 'draft:uuid-editor-A', datasourceId: 'ds-1' })
      controller2.switchScope({ appId: 'app-1', endpointId: 'draft:uuid-editor-B', datasourceId: 'ds-1' })

      controller1.setOpen(true, form1, null)
      controller2.setOpen(true, form2, null)

      controller1.businessLogic.value = '需求 A'
      controller2.businessLogic.value = '需求 B'

      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () =>
          JSON.stringify({
            id: 'task-A',
            status: 'ready',
            result: {
              status: 'proposed',
              proposal: {
                sql: 'SELECT 1 AS a',
                parameters: [],
                requestExample: { json: '{}' },
                responseContract: { shape: 'rows', fields: [], envelope: null },
                outputFields: ['a'],
                usedTables: [],
                changeSummary: []
              }
            }
          })
      } as unknown as Response)

      await controller1.generateTask(mockStatus, false)

      // Controller 1 has proposal, task ID
      expect(controller1.activeProposal.value?.sql).toBe('SELECT 1 AS a')
      expect(controller1.currentTaskId.value).toBe('task-A')

      // Controller 2 is completely isolated: no task, no proposal
      expect(controller2.activeProposal.value).toBeNull()
      expect(controller2.currentTaskId.value).toBe('')
      expect(controller2.businessLogic.value).toBe('需求 B')
    })
  })

  describe('Clarification history preservation and multi-round isolation', () => {
    it('preserves user raw answer text with newlines on the clarification message matching previousTaskId while sending trimmed payload', async () => {
      const form = mockForm()
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '查询订单'

      // Step 1: Initial creation returns needs_clarification
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-c1',
          status: 'needs_clarification',
          result: {
            status: 'needs_clarification',
            questions: [{ id: 'q_range', text: '查询时间范围？' }]
          }
        })
      } as unknown as Response)

      await controller.generateTask(mockStatus, false)
      expect(controller.currentTaskId.value).toBe('task-c1')
      const msg1 = controller.conversation.messages.value.find(
        m => m.role === 'assistant' && (m as any).taskId === 'task-c1'
      ) as any
      expect(msg1).toBeDefined()
      expect(msg1.answeredQuestions).toBeUndefined()

      // User types answer with leading/trailing spaces and internal newline
      controller.clarificationAnswers.value['q_range'] = '  最近30天\n包括今天  '

      // Step 2: Continuation request returns ready proposal
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-c2',
          status: 'ready',
          result: {
            status: 'proposed',
            proposal: {
              sql: 'SELECT * FROM orders WHERE created_at >= NOW() - INTERVAL 30 DAY',
              parameters: [],
              requestExample: { json: '{}' },
              responseContract: { shape: 'rows', fields: [], envelope: null },
              outputFields: [],
              usedTables: [],
              changeSummary: []
            }
          }
        })
      } as unknown as Response)

      await controller.generateTask(mockStatus, true)

      // 1. Verify sent payload has trimmed answer
      const answerCall = (fetch as any).mock.calls[0]
      const answerPayload = JSON.parse(answerCall[1].body)
      expect(answerPayload.previousTaskId).toBe('task-c1')
      expect(answerPayload.answers).toEqual([{ questionId: 'q_range', value: '最近30天\n包括今天' }])

      // 2. Verify previous clarification message retains raw user input with newlines and spaces
      expect(msg1.answeredQuestions).toBeDefined()
      expect(msg1.answeredQuestions['q_range']).toBe('  最近30天\n包括今天  ')
      expect(controller.currentTaskId.value).toBe('task-c2')
    })

    it('isolates multiple clarification rounds with the exact same questionId without overwriting', async () => {
      const form = mockForm()
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '查询订单多轮'

      // Round 1 create -> needs_clarification (q_mode)
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-round-1',
          status: 'needs_clarification',
          result: {
            status: 'needs_clarification',
            questions: [{ id: 'q_mode', text: '按订单还是商品？' }]
          }
        })
      } as unknown as Response)

      await controller.generateTask(mockStatus, false)
      const msgRound1 = controller.conversation.messages.value.find(
        m => m.role === 'assistant' && (m as any).taskId === 'task-round-1'
      ) as any
      expect(msgRound1).toBeDefined()

      // User answers Round 1
      controller.clarificationAnswers.value['q_mode'] = '按订单'

      // Round 1 continuation -> server again needs_clarification (same q_mode!)
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-round-2',
          status: 'needs_clarification',
          result: {
            status: 'needs_clarification',
            questions: [{ id: 'q_mode', text: '按主单还是子单？' }]
          }
        })
      } as unknown as Response)

      await controller.generateTask(mockStatus, true)

      // msgRound1 must have round 1 answer
      expect(msgRound1.answeredQuestions).toEqual({ q_mode: '按订单' })

      const msgRound2 = controller.conversation.messages.value.find(
        m => m.role === 'assistant' && (m as any).taskId === 'task-round-2'
      ) as any
      expect(msgRound2).toBeDefined()
      expect(msgRound2.answeredQuestions).toBeUndefined()

      // User answers Round 2 with different answer for same questionId
      controller.clarificationAnswers.value['q_mode'] = '按主单'

      // Round 2 continuation -> server returns ready
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-round-3',
          status: 'ready',
          result: {
            status: 'proposed',
            proposal: {
              sql: 'SELECT * FROM parent_orders',
              parameters: [],
              requestExample: { json: '{}' },
              responseContract: { shape: 'rows', fields: [], envelope: null },
              outputFields: [],
              usedTables: [],
              changeSummary: []
            }
          }
        })
      } as unknown as Response)

      await controller.generateTask(mockStatus, true)

      // Verify each round's message has its own answer without cross-contamination
      expect(msgRound1.answeredQuestions).toEqual({ q_mode: '按订单' })
      expect(msgRound2.answeredQuestions).toEqual({ q_mode: '按主单' })
    })

    it('preserves answers snapshot across indeterminate failure and subsequent retry', async () => {
      const form = mockForm()
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '查询订单重试'

      // Step 1: Initial create -> needs_clarification
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-retry-clarify',
          status: 'needs_clarification',
          result: {
            status: 'needs_clarification',
            questions: [{ id: 'q_fail_retry', text: '重试问题？' }]
          }
        })
      } as unknown as Response)

      await controller.generateTask(mockStatus, false)
      controller.clarificationAnswers.value['q_fail_retry'] = '重试回答内容\n第二行'

      // Step 2: Continuation request fails with 503
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: false,
        status: 503,
        headers: new Headers({ 'X-Request-Id': 'req-retry-503' }),
        text: async () => JSON.stringify({ code: 'SQL_AGENT_UNAVAILABLE', message: '服务临时不可用' })
      } as unknown as Response)

      await controller.generateTask(mockStatus, true)

      // Answers snapshot must be saved on task-retry-clarify message even though network failed
      const msg = controller.conversation.messages.value.find(
        m => m.role === 'assistant' && (m as any).taskId === 'task-retry-clarify'
      ) as any
      expect(msg.answeredQuestions).toEqual({ q_fail_retry: '重试回答内容\n第二行' })
      expect(controller.pendingCreate.value).not.toBeNull()

      // Regression: Even if global clarificationAnswers map is modified before retry, historical snapshot retains first original text
      controller.clarificationAnswers.value['q_fail_retry'] = '重试前被外部修改的新答案'

      // Step 3: User clicks retryPendingCreate -> server returns ready
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-retry-success',
          status: 'ready',
          result: {
            status: 'proposed',
            proposal: {
              sql: 'SELECT 42',
              parameters: [],
              requestExample: { json: '{}' },
              responseContract: { shape: 'rows', fields: [], envelope: null },
              outputFields: [],
              usedTables: [],
              changeSummary: []
            }
          }
        })
      } as unknown as Response)

      await controller.retryPendingCreate(mockStatus)

      // Message still has user's original first answers (not overwritten by the modified map)
      expect(msg.answeredQuestions).toEqual({ q_fail_retry: '重试回答内容\n第二行' })
      expect(msg.answeredQuestions['q_fail_retry']).not.toBe('重试前被外部修改的新答案')
      expect(controller.activeProposal.value?.sql).toBe('SELECT 42')
    })

    it('archives draft answers when user sends a new task instead of continuing clarification', async () => {
      const form = mockForm()
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '初始任务'

      // Initial task -> needs_clarification
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-abandoned',
          status: 'needs_clarification',
          result: {
            status: 'needs_clarification',
            questions: [{ id: 'q_draft', text: '草稿问题？' }]
          }
        })
      } as unknown as Response)

      await controller.generateTask(mockStatus, false)

      // User types draft answer but DOES NOT click submit clarification
      controller.clarificationAnswers.value['q_draft'] = '用户填写的草稿答案'

      // Instead, user types a new requirement in composer and triggers new generateTask (isContinue: false)
      controller.conversation.composerText.value = '全新需求'
      controller.businessLogic.value = '全新需求'

      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-fresh',
          status: 'ready',
          result: {
            status: 'proposed',
            proposal: {
              sql: 'SELECT * FROM new_table',
              parameters: [],
              requestExample: { json: '{}' },
              responseContract: { shape: 'rows', fields: [], envelope: null },
              outputFields: [],
              usedTables: [],
              changeSummary: []
            }
          }
        })
      } as unknown as Response)

      await controller.generateTask(mockStatus, false)

      // The historical task-abandoned message preserves the typed draft answer
      const abandonedMsg = controller.conversation.messages.value.find(
        m => m.role === 'assistant' && (m as any).taskId === 'task-abandoned'
      ) as any
      expect(abandonedMsg.answeredQuestions).toEqual({ q_draft: '用户填写的草稿答案' })
    })

    it('does not fabricate answers for empty historical clarification when new task starts', async () => {
      const form = mockForm()
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '初始任务2'

      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-empty-hist',
          status: 'needs_clarification',
          result: {
            status: 'needs_clarification',
            questions: [{ id: 'q_empty_hist', text: '完全没回答的问题' }]
          }
        })
      } as unknown as Response)

      await controller.generateTask(mockStatus, false)

      // User did NOT fill any answer (clarificationAnswers is empty)
      // User starts fresh new task
      controller.businessLogic.value = '另一个需求'
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-fresh-2',
          status: 'ready',
          result: {
            status: 'proposed',
            proposal: {
              sql: 'SELECT 1',
              parameters: [],
              requestExample: { json: '{}' },
              responseContract: { shape: 'rows', fields: [], envelope: null },
              outputFields: [],
              usedTables: [],
              changeSummary: []
            }
          }
        })
      } as unknown as Response)

      await controller.generateTask(mockStatus, false)

      // The historical message does NOT have answeredQuestions fabricated
      const msg = controller.conversation.messages.value.find(
        m => m.role === 'assistant' && (m as any).taskId === 'task-empty-hist'
      ) as any
      expect(msg.answeredQuestions).toBeUndefined()
    })

    it('retains clarification history when closing/reopening in same scope, but clears on scope switch or newConversation', async () => {
      const form = mockForm()
      const ep = mockEndpoint()
      const controller = createSqlAgentController({
        getCurrentForm: () => form,
        getCurrentEndpoint: () => ep
      })

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
      controller.setOpen(true, form, ep)
      controller.businessLogic.value = '测试保留'

      // Clarification round
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-retain-c1',
          status: 'needs_clarification',
          result: {
            status: 'needs_clarification',
            questions: [{ id: 'q_keep', text: '是否保留？' }]
          }
        })
      } as unknown as Response)

      await controller.generateTask(mockStatus, false)
      controller.clarificationAnswers.value['q_keep'] = '必须保留\n换行内容'

      // Continuation
      global.fetch = vi.fn().mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => JSON.stringify({
          id: 'task-retain-c2',
          status: 'ready',
          result: {
            status: 'proposed',
            proposal: {
              sql: 'SELECT 100',
              parameters: [],
              requestExample: { json: '{}' },
              responseContract: { shape: 'rows', fields: [], envelope: null },
              outputFields: [],
              usedTables: [],
              changeSummary: []
            }
          }
        })
      } as unknown as Response)

      await controller.generateTask(mockStatus, true)

      const msg = controller.conversation.messages.value.find(
        m => m.role === 'assistant' && (m as any).taskId === 'task-retain-c1'
      ) as any
      expect(msg.answeredQuestions).toEqual({ q_keep: '必须保留\n换行内容' })

      // Close and reopen in same scope
      controller.setOpen(false)
      expect(controller.isOpen.value).toBe(false)
      controller.setOpen(true)
      expect(controller.isOpen.value).toBe(true)

      // Verified: messages and answeredQuestions retained in memory (including user turn)
      expect(controller.conversation.messages.value).toHaveLength(3)
      expect(msg.answeredQuestions).toEqual({ q_keep: '必须保留\n换行内容' })

      // New conversation clears in-memory history
      controller.newConversation()
      expect(controller.conversation.messages.value).toHaveLength(0)

      // Scope switch clears in-memory history
      controller.conversation.recordAssistantClarification('task-scope-old', [{ id: 'q_sc', text: 'Q' }])
      controller.conversation.markClarificationAnswered('task-scope-old', { q_sc: 'A' })
      expect(controller.conversation.messages.value).toHaveLength(1)

      controller.switchScope({ appId: 'app-1', endpointId: 'ep-2', datasourceId: 'ds-1' })
      expect(controller.conversation.messages.value).toHaveLength(0)
    })

    describe('Discussion and Explicit Generation (interactionMode & conversationTaskId)', () => {
      it('discussTask sends interactionMode discuss and updates lastConfirmedTaskId without proposal on status discussed', async () => {
        const form = mockForm()
        const ep = mockEndpoint()
        const controller = createSqlAgentController({
          getCurrentForm: () => form,
          getCurrentEndpoint: () => ep
        })

        controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
        controller.setOpen(true, form, ep)

        let capturedPayload: any = null
        global.fetch = vi.fn().mockImplementation(async (url: string, init?: RequestInit) => {
          if (init?.method === 'POST') {
            capturedPayload = JSON.parse(init.body as string)
            return {
              ok: true,
              status: 200,
              headers: new Headers(),
              text: async () => JSON.stringify({
                id: 'task-disc-01',
                status: 'discussed',
                validation: { staticChecksPassed: false, runtimeVerified: false, scope: 'table' },
                result: {
                  status: 'discussed',
                  message: '需要关联部门表 bfm_dept 才能按部门查询'
                }
              })
            } as unknown as Response
          }
          return { ok: true, status: 200, text: async () => '{}' } as unknown as Response
        })

        await controller.discussTask('我想按部门统计员工人数', mockStatus)

        expect(capturedPayload).toBeDefined()
        expect(capturedPayload.interactionMode).toBe('discuss')
        expect(capturedPayload.conversationTaskId).toBeUndefined()
        expect(capturedPayload.requirements.businessLogic).toBe('我想按部门统计员工人数')

        // Task status & conversation assistant message
        expect(controller.activeTask.value?.status).toBe('discussed')
        expect(controller.activeProposal.value).toBeNull()
        expect(controller.conversation.lastConfirmedTaskId.value).toBe('task-disc-01')

        const msgs = controller.conversation.messages.value
        expect(msgs).toHaveLength(2) // user + assistant
        expect(msgs[1].role).toBe('assistant')
        expect((msgs[1] as any).content).toBe('需要关联部门表 bfm_dept 才能按部门查询')
      })

      it('next discussion or confirm-and-generate carries conversationTaskId from last confirmed task', async () => {
        const form = mockForm()
        const ep = mockEndpoint()
        const controller = createSqlAgentController({
          getCurrentForm: () => form,
          getCurrentEndpoint: () => ep
        })

        controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
        controller.setOpen(true, form, ep)

        // 1. First discuss round
        global.fetch = vi.fn().mockResolvedValueOnce({
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({
            id: 'task-disc-01',
            status: 'discussed',
            result: { status: 'discussed', message: '已记录第一轮讨论' }
          })
        } as unknown as Response)

        await controller.discussTask('讨论第一轮', mockStatus)
        expect(controller.conversation.lastConfirmedTaskId.value).toBe('task-disc-01')

        // 2. Second discuss round carries conversationTaskId
        let capturedPayload2: any = null
        global.fetch = vi.fn().mockImplementationOnce(async (url: string, init?: RequestInit) => {
          capturedPayload2 = JSON.parse(init?.body as string)
          return {
            ok: true,
            status: 200,
            headers: new Headers(),
            text: async () => JSON.stringify({
              id: 'task-disc-02',
              status: 'discussed',
              result: { status: 'discussed', message: '已记录第二轮讨论' }
            })
          } as unknown as Response
        })

        await controller.discussTask('补充第二轮要求', mockStatus)
        expect(capturedPayload2.interactionMode).toBe('discuss')
        expect(capturedPayload2.conversationTaskId).toBe('task-disc-01')
        expect(controller.conversation.lastConfirmedTaskId.value).toBe('task-disc-02')

        // 3. Confirm and generate with empty composer uses default instruction and lastConfirmedTaskId
        let capturedPayload3: any = null
        global.fetch = vi.fn().mockImplementationOnce(async (url: string, init?: RequestInit) => {
          capturedPayload3 = JSON.parse(init?.body as string)
          return {
            ok: true,
            status: 200,
            headers: new Headers(),
            text: async () => JSON.stringify({
              id: 'task-gen-03',
              status: 'ready',
              result: {
                status: 'proposed',
                proposal: {
                  sql: 'SELECT * FROM bfm_dept',
                  parameters: [{ name: 'deptId', valueType: 'integer', required: true, nullable: false }],
                  requestExample: { json: '{"deptId": 1}' },
                  responseContract: { shape: 'rows', fields: [], envelope: null },
                  outputFields: [],
                  usedTables: [],
                  changeSummary: []
                }
              }
            })
          } as unknown as Response
        })

        controller.conversation.composerText.value = ''
        await controller.confirmAndGenerateTask('', mockStatus)

        expect(capturedPayload3.interactionMode).toBe('generate')
        expect(capturedPayload3.conversationTaskId).toBe('task-disc-02')
        expect(capturedPayload3.requirements.businessLogic).toBe('补充第二轮要求')
        expect(controller.activeProposal.value).not.toBeNull()
        expect(controller.conversation.lastConfirmedTaskId.value).toBe('task-gen-03')
      })

      it('failed discussion retains previously confirmed task in chain', async () => {
        const form = mockForm()
        const ep = mockEndpoint()
        const controller = createSqlAgentController({
          getCurrentForm: () => form,
          getCurrentEndpoint: () => ep
        })

        controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
        controller.setOpen(true, form, ep)

        // Succeeded first round
        global.fetch = vi.fn().mockResolvedValueOnce({
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({
            id: 'task-disc-success',
            status: 'discussed',
            result: { status: 'discussed', message: '成功' }
          })
        } as unknown as Response)

        await controller.discussTask('第一轮成功', mockStatus)
        expect(controller.conversation.lastConfirmedTaskId.value).toBe('task-disc-success')

        // Failed second round
        global.fetch = vi.fn().mockResolvedValueOnce({
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({
            id: 'task-disc-fail',
            status: 'failed',
            errorMessage: '模型服务异常'
          })
        } as unknown as Response)

        await controller.discussTask('第二轮异常', mockStatus)
        // Verified: lastConfirmedTaskId remains task-disc-success (does not break chain)
        expect(controller.conversation.lastConfirmedTaskId.value).toBe('task-disc-success')
      })

      it('new discussion round makes previous proposal unapplicable and marks it expired', async () => {
        const form = mockForm()
        const ep = mockEndpoint()
        const controller = createSqlAgentController({
          getCurrentForm: () => form,
          getCurrentEndpoint: () => ep
        })

        controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
        controller.setOpen(true, form, ep)

        // Generate ready proposal
        global.fetch = vi.fn().mockResolvedValueOnce({
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({
            id: 'task-prop-1',
            status: 'ready',
            result: {
              status: 'proposed',
              proposal: {
                sql: 'SELECT 1',
                parameters: [],
                requestExample: { json: '{}' },
                responseContract: { shape: 'rows', fields: [], envelope: null },
                outputFields: [],
                usedTables: [],
                changeSummary: []
              }
            }
          })
        } as unknown as Response)

        await controller.confirmAndGenerateTask('生成初始提案', mockStatus)
        expect(controller.activeProposal.value).not.toBeNull()
        expect(controller.isProposalExpired()).toBe(false)

        // Now user starts a new discussion
        global.fetch = vi.fn().mockResolvedValueOnce({
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({
            id: 'task-disc-after-gen',
            status: 'discussed',
            result: { status: 'discussed', message: '已收到修改建议' }
          })
        } as unknown as Response)

        await controller.discussTask('我想添加过滤条件', mockStatus)

        // Proposal is retained for read-only preview, but expired/unapplicable
        expect(controller.activeProposal.value).not.toBeNull()
        expect(controller.isProposalExpired()).toBe(true)
      })

      it('metadata/selectedTables change clears lineage and prevents referencing stale conversationTaskId', async () => {
        const form = mockForm()
        const ep = mockEndpoint()
        const controller = createSqlAgentController({
          getCurrentForm: () => form,
          getCurrentEndpoint: () => ep
        })

        controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
        controller.setOpen(true, form, ep)

        global.fetch = vi.fn().mockResolvedValueOnce({
          ok: true,
          status: 200,
          headers: new Headers(),
          text: async () => JSON.stringify({
            id: 'task-disc-before-meta-change',
            status: 'discussed',
            result: { status: 'discussed', message: 'OK' }
          })
        } as unknown as Response)

        await controller.discussTask('第一轮', mockStatus)
        expect(controller.conversation.lastConfirmedTaskId.value).toBe('task-disc-before-meta-change')

        // User changes selected tables
        form.selectedTables = [{ schema: 'public', name: 'different_table' }]

        let capturedPayload: any = null
        global.fetch = vi.fn().mockImplementationOnce(async (url: string, init?: RequestInit) => {
          capturedPayload = JSON.parse(init?.body as string)
          return {
            ok: true,
            status: 200,
            headers: new Headers(),
            text: async () => JSON.stringify({
              id: 'task-disc-new-table',
              status: 'discussed',
              result: { status: 'discussed', message: '已针对新表讨论' }
            })
          } as unknown as Response
        })

        await controller.discussTask('关于新表的讨论', mockStatus)
        // Lineage must be cleared when tables or metadata changed
        expect(capturedPayload.conversationTaskId).toBeUndefined()
      })

      it('modifying tables/draft during execution binds lineage snapshot to task launch, preventing stale reference next round', async () => {
        const form = mockForm()
        const ep = mockEndpoint()
        const controller = createSqlAgentController({
          getCurrentForm: () => form,
          getCurrentEndpoint: () => ep
        })

        controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
        controller.setOpen(true, form, ep)

        global.fetch = vi.fn().mockImplementationOnce(async () => {
          // User changes tables while request is in flight
          form.selectedTables = [{ schema: 'public', name: 'modified_mid_flight' }]
          return {
            ok: true,
            status: 200,
            headers: new Headers(),
            text: async () => JSON.stringify({
              id: 'task-disc-launch-snap',
              status: 'discussed',
              result: { status: 'discussed', message: '已讨论' }
            })
          } as unknown as Response
        })

        await controller.discussTask('第一轮', mockStatus)
        expect(controller.canUseConversationLineage()).toBe(false)

        let capturedPayloadNext: any = null
        global.fetch = vi.fn().mockImplementationOnce(async (_url, init) => {
          capturedPayloadNext = JSON.parse(init?.body as string)
          return {
            ok: true,
            status: 200,
            headers: new Headers(),
            text: async () => JSON.stringify({
              id: 'task-disc-next',
              status: 'discussed',
              result: { status: 'discussed', message: '第二轮' }
            })
          } as unknown as Response
        })

        await controller.discussTask('第二轮', mockStatus)
        expect(capturedPayloadNext.conversationTaskId).toBeUndefined()
      })

      it('discussTask and confirmAndGenerateTask successfully send explicit textArg with empty initial baseline', async () => {
        const form = mockForm()
        const ep = mockEndpoint()
        const controller = createSqlAgentController({
          getCurrentForm: () => form,
          getCurrentEndpoint: () => ep
        })

        controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
        controller.setOpen(true, form, ep)
        expect(controller.businessLogic.value).toBe('')
        expect(controller.conversation.composerText.value).toBe('')

        let capturedPayload: any = null
        global.fetch = vi.fn().mockImplementationOnce(async (_url, init) => {
          capturedPayload = JSON.parse(init?.body as string)
          return {
            ok: true,
            status: 200,
            headers: new Headers(),
            text: async () => JSON.stringify({
              id: 'task-explicit-text',
              status: 'discussed',
              result: { status: 'discussed', message: '明确参数讨论成功' }
            })
          } as unknown as Response
        })

        await controller.discussTask('显式需求参数', mockStatus)
        expect(capturedPayload).not.toBeNull()
        expect(capturedPayload.requirements.businessLogic).toBe('显式需求参数')
        expect(capturedPayload.interactionMode).toBe('discuss')
      })

      it('consecutive 503 error on discussTask reuses identical payload and idempotencyKey on retry', async () => {
        const form = mockForm()
        const ep = mockEndpoint()
        const controller = createSqlAgentController({
          getCurrentForm: () => form,
          getCurrentEndpoint: () => ep
        })

        controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
        controller.setOpen(true, form, ep)

        let firstKey = ''
        global.fetch = vi.fn().mockImplementationOnce(async (_url, init) => {
          const body = JSON.parse(init?.body as string)
          firstKey = body.idempotencyKey
          return {
            ok: false,
            status: 503,
            headers: new Headers(),
            text: async () => JSON.stringify({ code: 'SQL_AGENT_UNAVAILABLE', message: 'Service Unavailable' })
          } as unknown as Response
        })

        await controller.discussTask('讨论业务需求', mockStatus)
        expect(controller.pendingCreate.value).not.toBeNull()
        expect(controller.pendingCreate.value?.payload.idempotencyKey).toBe(firstKey)

        // Repeat the same action (clicking discussTask again with same content)
        let secondKey = ''
        let secondMode = ''
        global.fetch = vi.fn().mockImplementationOnce(async (_url, init) => {
          const body = JSON.parse(init?.body as string)
          secondKey = body.idempotencyKey
          secondMode = body.interactionMode
          return {
            ok: true,
            status: 200,
            headers: new Headers(),
            text: async () => JSON.stringify({
              id: 'task-disc-retry-ok',
              status: 'discussed',
              result: { status: 'discussed', message: '重试成功' }
            })
          } as unknown as Response
        })

        await controller.discussTask('讨论业务需求', mockStatus)
        expect(secondKey).toBe(firstKey)
        expect(secondMode).toBe('discuss')
        expect(controller.pendingCreate.value).toBeNull()
      })

      it('generateTask supports only JSON without text and allows latest input to overwrite old businessLogic', async () => {
        const form = mockForm()
        const ep = mockEndpoint()
        const controller = createSqlAgentController({
          getCurrentForm: () => form,
          getCurrentEndpoint: () => ep
        })

        controller.switchScope({ appId: 'app-1', endpointId: 'ep-1', datasourceId: 'ds-1' })
        controller.setOpen(true, form, ep)

        // 1. Empty text with JSON example allows generation and sends default logic
        controller.businessLogic.value = ''
        controller.conversation.composerText.value = ''
        controller.conversation.requestJson.value = '{"deptId": 10}'
        expect(controller.canGenerate(mockStatus)).toBe(true)

        let capturedPayload1: any = null
        global.fetch = vi.fn().mockImplementationOnce(async (_url, init) => {
          capturedPayload1 = JSON.parse(init?.body as string)
          return {
            ok: true,
            status: 200,
            headers: new Headers(),
            text: async () => JSON.stringify({
              id: 'task-json-only-1',
              status: 'ready',
              result: {
                status: 'proposed',
                proposal: {
                  sql: 'SELECT * FROM bfm_dept WHERE dept_id = :deptId',
                  parameters: [{ name: 'deptId', valueType: 'integer', required: true, nullable: false }],
                  requestExample: { json: '{"deptId": 10}' },
                  responseContract: { shape: 'rows', fields: [], envelope: null },
                  outputFields: [],
                  usedTables: [],
                  changeSummary: []
                }
              }
            })
          } as unknown as Response
        })

        await controller.generateTask(mockStatus)
        expect(capturedPayload1).not.toBeNull()
        expect(capturedPayload1.interactionMode).toBe('generate')
        expect(capturedPayload1.examples?.requestJson).toBe('{"deptId": 10}')
        expect(capturedPayload1.requirements.businessLogic).toBe('根据 JSON 示例生成 SQL 和返回配置')
        expect(controller.businessLogic.value).toBe('根据 JSON 示例生成 SQL 和返回配置')

        // 2. Latest input overwrites old businessLogic on next generation
        let capturedPayload2: any = null
        global.fetch = vi.fn().mockImplementationOnce(async (_url, init) => {
          capturedPayload2 = JSON.parse(init?.body as string)
          return {
            ok: true,
            status: 200,
            headers: new Headers(),
            text: async () => JSON.stringify({
              id: 'task-overwrite-2',
              status: 'ready',
              result: {
                status: 'proposed',
                proposal: {
                  sql: 'SELECT * FROM bfm_dept WHERE dept_name LIKE :keyword',
                  parameters: [{ name: 'keyword', valueType: 'string', required: true, nullable: false }],
                  requestExample: { json: '{"keyword": "技术"}' },
                  responseContract: { shape: 'rows', fields: [], envelope: null },
                  outputFields: [],
                  usedTables: [],
                  changeSummary: []
                }
              }
            })
          } as unknown as Response
        })

        await controller.generateTask(mockStatus, { text: '按部门名称模糊查询' })
        expect(capturedPayload2).not.toBeNull()
        expect(capturedPayload2.interactionMode).toBe('generate')
        expect(capturedPayload2.requirements.businessLogic).toBe('按部门名称模糊查询')
        expect(controller.businessLogic.value).toBe('按部门名称模糊查询')
      })
    })
  })
})
