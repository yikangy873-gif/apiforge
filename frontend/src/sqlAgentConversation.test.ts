import { describe, it, expect } from 'vitest'
import {
  createSqlAgentConversation,
  formatExamplesPayload
} from './sqlAgentConversation'
import type { SqlAgentDraftSubset, SqlAgentProposal } from './api/sqlAgent'

describe('sqlAgentConversation', () => {
  const sampleDraft: SqlAgentDraftSubset = {
    mode: 'script',
    method: 'GET',
    datasourceId: 'ds-1',
    rowVersion: 1,
    sql: 'SELECT 1',
    params: [],
    jsonExample: '',
    responseShape: 'rows',
    responseTemplate: '',
    responseEncoding: 'legacy'
  }

  describe('formatExamplesPayload', () => {
    it('returns undefined if both request and response are empty or whitespace', () => {
      expect(formatExamplesPayload('', '')).toBeUndefined()
      expect(formatExamplesPayload('   ', undefined)).toBeUndefined()
    })

    it('returns only requestJson if responseJson is empty (no null or empty string sent)', () => {
      const res = formatExamplesPayload('{"id": 1}', '  ')
      expect(res).toEqual({ requestJson: '{"id": 1}' })
      expect('responseJson' in (res || {})).toBe(false)
    })

    it('returns only responseJson if requestJson is empty', () => {
      const res = formatExamplesPayload('', '{"name": "test"}')
      expect(res).toEqual({ responseJson: '{"name": "test"}' })
      expect('requestJson' in (res || {})).toBe(false)
    })

    it('returns both when both are provided', () => {
      const res = formatExamplesPayload('{"id": 1}', '{"name": "test"}')
      expect(res).toEqual({
        requestJson: '{"id": 1}',
        responseJson: '{"name": "test"}'
      })
    })
  })

  describe('Conversation Flow & Task Creation Payloads', () => {
    it('creates fresh first round request without refineTaskId or previousTaskId', () => {
      const conv = createSqlAgentConversation()
      conv.requestJson.value = '{"staffName": "demo"}'

      const payload = conv.buildTaskCreateRequest({
        idempotencyKey: 'idemp-1',
        draft: sampleDraft,
        tables: [{ schema: 'public', name: 'users' }],
        businessLogic: '按姓名查询用户',
        relations: []
      })

      expect(payload.idempotencyKey).toBe('idemp-1')
      expect(payload.requirements.businessLogic).toBe('按姓名查询用户')
      expect(payload.examples).toEqual({ requestJson: '{"staffName": "demo"}' })
      expect(payload.refineTaskId).toBeUndefined()
      expect(payload.previousTaskId).toBeUndefined()
      expect(payload.answers).toBeUndefined()
    })

    it('creates refine round request when previous task was ready', () => {
      const conv = createSqlAgentConversation()
      const mockProposal: SqlAgentProposal = {
        sql: 'SELECT * FROM users',
        parameters: [],
        requestExample: { json: '{}' },
        responseContract: { shape: 'rows', fields: [], envelope: null },
        outputFields: [],
        usedTables: [],
        changeSummary: []
      }

      // Record ready assistant proposal
      conv.recordAssistantProposal('task-ready-100', mockProposal)
      expect(conv.lastReadyTaskId.value).toBe('task-ready-100')
      expect(conv.isApplied.value).toBe(false)

      conv.requestJson.value = '{"staffName": "demo"}'
      conv.responseJson.value = '[{"id": 1}]'

      const payload = conv.buildTaskCreateRequest({
        idempotencyKey: 'idemp-refine-2',
        draft: sampleDraft,
        tables: [{ schema: 'public', name: 'users' }],
        businessLogic: '改成模糊查询',
        relations: [],
        isRefine: true
      })

      expect(payload.idempotencyKey).toBe('idemp-refine-2')
      expect(payload.refineTaskId).toBe('task-ready-100')
      expect(payload.previousTaskId).toBeUndefined()
      expect(payload.examples).toEqual({
        requestJson: '{"staffName": "demo"}',
        responseJson: '[{"id": 1}]'
      })
    })

    it('creates clarification round request using frozen input and previousTaskId without refineTaskId', () => {
      const conv = createSqlAgentConversation()

      // Frozen input from the round that received clarification
      conv.freezeInputForRound({
        draft: sampleDraft,
        tables: [{ schema: 'public', name: 'users' }],
        requirements: {
          businessLogic: '按姓名查询员工',
          inputs: [],
          outputs: []
        },
        relations: [],
        examples: { requestJson: '{"staffName": "XX"}' },
        baseline: 'baseline-hash-1'
      })

      // Even if user types in composer or changes examples locally, clarification must send frozen inputs
      conv.composerText.value = 'modified locally'
      conv.requestJson.value = '{"modified": true}'

      const payload = conv.buildTaskCreateRequest({
        idempotencyKey: 'idemp-clarify-3',
        draft: sampleDraft,
        tables: [{ schema: 'public', name: 'users' }],
        businessLogic: 'modified locally',
        relations: [],
        isClarificationAnswer: true,
        previousTaskId: 'task-needs-clarify-50',
        answers: [{ questionId: 'q1', value: '返回列表' }]
      })

      expect(payload.previousTaskId).toBe('task-needs-clarify-50')
      expect(payload.answers).toEqual([{ questionId: 'q1', value: '返回列表' }])
      expect(payload.refineTaskId).toBeUndefined()
      expect(payload.requirements.businessLogic).toBe('按姓名查询员工') // frozen!
      expect(payload.examples).toEqual({ requestJson: '{"staffName": "XX"}' }) // frozen!
    })

    it('new conversation resets messages, examples, and lastReadyTaskId but keeps external state untouched', () => {
      const conv = createSqlAgentConversation()
      conv.recordUserTurn('first question')
      conv.lastReadyTaskId.value = 'task-1'
      conv.requestJson.value = '{"a": 1}'
      conv.responseJson.value = '{"b": 2}'

      expect(conv.messages.value.length).toBe(1)
      expect(conv.lastReadyTaskId.value).toBe('task-1')

      conv.startNewConversation()

      expect(conv.messages.value.length).toBe(0)
      expect(conv.lastReadyTaskId.value).toBe('')
      expect(conv.requestJson.value).toBe('')
      expect(conv.responseJson.value).toBe('')
      expect(conv.frozenRoundInput.value).toBeNull()
    })

    it('markClarificationAnswered stores answers on exact matching assistant message without affecting other rounds with same questionId', () => {
      const conv = createSqlAgentConversation()
      const msg1 = conv.recordAssistantClarification('task-r1', [
        { id: 'q_same', text: '轮次1问题' }
      ])
      const msg2 = conv.recordAssistantClarification('task-r2', [
        { id: 'q_same', text: '轮次2问题' }
      ])

      expect(msg1.answeredQuestions).toBeUndefined()
      expect(msg2.answeredQuestions).toBeUndefined()

      conv.markClarificationAnswered('task-r1', { q_same: '答案 1\n带换行' })

      expect(msg1.answeredQuestions).toEqual({ q_same: '答案 1\n带换行' })
      expect(msg2.answeredQuestions).toBeUndefined()

      conv.markClarificationAnswered('task-r2', { q_same: '答案 2' })

      expect(msg1.answeredQuestions).toEqual({ q_same: '答案 1\n带换行' })
      expect(msg2.answeredQuestions).toEqual({ q_same: '答案 2' })
    })

    describe('Discussion and conversationTaskId lineage', () => {
      it('recordAssistantDiscussion records message without updating lastReadyTaskId and tracks confirmed task', () => {
        const conv = createSqlAgentConversation()
        const msg = conv.recordAssistantDiscussion('task-disc-1', '我已理解需求，建议关联部门表')

        expect(msg.role).toBe('assistant')
        expect(msg.status).toBe('discussed')
        expect(msg.content).toBe('我已理解需求，建议关联部门表')
        expect(conv.lastReadyTaskId.value).toBe('')
        expect(conv.lastConfirmedTaskId.value).toBe('task-disc-1')
      })

      it('buildTaskCreateRequest supports interactionMode discuss and conversationTaskId', () => {
        const conv = createSqlAgentConversation()
        const payload = conv.buildTaskCreateRequest({
          idempotencyKey: 'idemp-disc-1',
          draft: sampleDraft,
          tables: [{ schema: 'public', name: 'users' }],
          businessLogic: '按部门统计人数',
          relations: [],
          interactionMode: 'discuss',
          conversationTaskId: 'task-parent-1'
        })

        expect(payload.interactionMode).toBe('discuss')
        expect(payload.conversationTaskId).toBe('task-parent-1')
        expect(payload.previousTaskId).toBeUndefined()
        expect(payload.refineTaskId).toBeUndefined()
      })

      it('clarification continuation preserves interactionMode generate and excludes conversationTaskId', () => {
        const conv = createSqlAgentConversation()
        conv.freezeInputForRound({
          draft: sampleDraft,
          tables: [{ schema: 'public', name: 'users' }],
          requirements: { businessLogic: '查询员工', inputs: [], outputs: [] },
          relations: [],
          baseline: 'base-1'
        })

        const payload = conv.buildTaskCreateRequest({
          idempotencyKey: 'idemp-clarify-gen',
          draft: sampleDraft,
          tables: [{ schema: 'public', name: 'users' }],
          businessLogic: 'ignored',
          relations: [],
          isClarificationAnswer: true,
          previousTaskId: 'task-clarify-99',
          answers: [{ questionId: 'q1', value: '全部' }],
          interactionMode: 'generate',
          conversationTaskId: 'task-parent-should-be-omitted'
        })

        expect(payload.interactionMode).toBe('generate')
        expect(payload.previousTaskId).toBe('task-clarify-99')
        expect(payload.conversationTaskId).toBeUndefined()
        expect(payload.refineTaskId).toBeUndefined()
      })
    })
  })
})
