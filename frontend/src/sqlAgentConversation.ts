import { ref, computed } from 'vue'
import type {
  SqlAgentDraftSubset,
  SqlAgentTableSelection,
  SqlAgentRequirements,
  SqlAgentClarificationAnswer,
  SqlAgentClarificationQuestion,
  SqlAgentExamples,
  SqlAgentTaskCreateRequest,
  SqlAgentProposal
} from './api/sqlAgent'
import { validateRequestJson, validateResponseJson } from './json/sqlAgentJsonValidator'

export interface ChatMessageUser {
  id: string
  role: 'user'
  content: string
  timestamp: number
  examples?: {
    requestJson?: string
    responseJson?: string
  }
}

export interface ChatMessageAssistant {
  id: string
  role: 'assistant'
  content: string
  timestamp: number
  status?: string
  taskId?: string
  questions?: SqlAgentClarificationQuestion[]
  proposal?: SqlAgentProposal
  answeredQuestions?: Record<string, string>
  suggestedActions?: string[]
}

export interface ChatMessageSystem {
  id: string
  role: 'system'
  content: string
  timestamp: number
  level?: 'info' | 'warning' | 'error'
}

export type ChatMessage = ChatMessageUser | ChatMessageAssistant | ChatMessageSystem

export interface FrozenRoundInput {
  draft: SqlAgentDraftSubset
  tables: SqlAgentTableSelection[]
  requirements: SqlAgentRequirements
  relations: string[]
  examples?: SqlAgentExamples
  baseline: string
}

function generateId(prefix = 'msg'): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return `${prefix}-${crypto.randomUUID()}`
  }
  return `${prefix}-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`
}

export function formatExamplesPayload(
  requestJson?: string,
  responseJson?: string
): SqlAgentExamples | undefined {
  const hasReq = !!(requestJson && requestJson.trim().length > 0)
  const hasRes = !!(responseJson && responseJson.trim().length > 0)

  if (!hasReq && !hasRes) {
    return undefined
  }

  const examples: SqlAgentExamples = {}
  if (hasReq) {
    examples.requestJson = requestJson!
  }
  if (hasRes) {
    examples.responseJson = responseJson!
  }
  return examples
}

export function createSqlAgentConversation() {
  const messages = ref<ChatMessage[]>([])
  const composerText = ref('')
  const requestJson = ref('')
  const responseJson = ref('')
  const lastReadyTaskId = ref<string>('')
  const lastConfirmedTaskId = ref<string>('')
  const isApplied = ref(false)
  const frozenRoundInput = ref<FrozenRoundInput | null>(null)

  const requestJsonValidation = computed(() => validateRequestJson(requestJson.value))
  const responseJsonValidation = computed(() => validateResponseJson(responseJson.value))

  const requestJsonError = computed(() =>
    requestJsonValidation.value.valid ? null : (requestJsonValidation.value.error || '请求 JSON 格式无效')
  )
  const responseJsonError = computed(() =>
    responseJsonValidation.value.valid ? null : (responseJsonValidation.value.error || '返回 JSON 格式无效')
  )

  const areExamplesValid = computed(() =>
    requestJsonValidation.value.valid && responseJsonValidation.value.valid
  )

  function addMessage(msg: ChatMessage) {
    messages.value.push(msg)
  }

  function recordUserTurn(
    content: string,
    examples?: { requestJson?: string; responseJson?: string }
  ): ChatMessageUser {
    const formattedExamples = examples ? formatExamplesPayload(examples.requestJson, examples.responseJson) : undefined
    const msg: ChatMessageUser = {
      id: generateId('user'),
      role: 'user',
      content,
      timestamp: Date.now(),
      examples: formattedExamples ? {
        requestJson: formattedExamples.requestJson,
        responseJson: formattedExamples.responseJson
      } : undefined
    }
    messages.value.push(msg)
    return msg
  }

  function recordAssistantDiscussion(
    taskId: string,
    message: string
  ): ChatMessageAssistant {
    lastConfirmedTaskId.value = taskId
    const msg: ChatMessageAssistant = {
      id: generateId('asst'),
      role: 'assistant',
      content: message,
      timestamp: Date.now(),
      status: 'discussed',
      taskId
    }
    messages.value.push(msg)
    return msg
  }

  function recordAssistantClarification(
    taskId: string,
    questions: SqlAgentClarificationQuestion[],
    message = '请确认以下规则以继续生成：'
  ): ChatMessageAssistant {
    lastConfirmedTaskId.value = taskId
    const msg: ChatMessageAssistant = {
      id: generateId('asst'),
      role: 'assistant',
      content: message,
      timestamp: Date.now(),
      status: 'needs_clarification',
      taskId,
      questions: [...questions]
    }
    messages.value.push(msg)
    return msg
  }

  function recordAssistantProposal(
    taskId: string,
    proposal: SqlAgentProposal,
    message = 'SQL 已生成。确认后可应用到草稿，再前往测试工作台。',
    suggestedActions?: string[]
  ): ChatMessageAssistant {
    lastConfirmedTaskId.value = taskId
    lastReadyTaskId.value = taskId
    isApplied.value = false
    const msg: ChatMessageAssistant = {
      id: generateId('asst'),
      role: 'assistant',
      content: message,
      timestamp: Date.now(),
      status: 'ready',
      taskId,
      proposal,
      suggestedActions: suggestedActions ? [...suggestedActions] : ['改成模糊查询']
    }
    messages.value.push(msg)
    return msg
  }

  function recordAssistantFailure(
    taskId: string,
    errorMessage: string
  ): ChatMessageAssistant {
    const msg: ChatMessageAssistant = {
      id: generateId('asst'),
      role: 'assistant',
      content: errorMessage,
      timestamp: Date.now(),
      status: 'failed',
      taskId
    }
    messages.value.push(msg)
    return msg
  }

  function recordSystemMessage(
    content: string,
    level: 'info' | 'warning' | 'error' = 'info'
  ): ChatMessageSystem {
    const msg: ChatMessageSystem = {
      id: generateId('sys'),
      role: 'system',
      content,
      timestamp: Date.now(),
      level
    }
    messages.value.push(msg)
    return msg
  }

  function markClarificationAnswered(taskId: string, answers: Record<string, string>) {
    const target = messages.value.find(
      m => m.role === 'assistant' && (m as ChatMessageAssistant).taskId === taskId
    ) as ChatMessageAssistant | undefined
    if (target) {
      target.answeredQuestions = { ...(target.answeredQuestions || {}), ...answers }
    }
  }

  function startNewConversation() {
    messages.value = []
    composerText.value = ''
    requestJson.value = ''
    responseJson.value = ''
    lastReadyTaskId.value = ''
    lastConfirmedTaskId.value = ''
    isApplied.value = false
    frozenRoundInput.value = null
  }

  function freezeInputForRound(input: FrozenRoundInput) {
    frozenRoundInput.value = {
      draft: JSON.parse(JSON.stringify(input.draft)),
      tables: JSON.parse(JSON.stringify(input.tables)),
      requirements: JSON.parse(JSON.stringify(input.requirements)),
      relations: [...input.relations],
      examples: input.examples ? { ...input.examples } : undefined,
      baseline: input.baseline
    }
  }

  interface BuildPayloadParams {
    idempotencyKey: string
    draft: SqlAgentDraftSubset
    tables: SqlAgentTableSelection[]
    businessLogic: string
    inputs?: string[]
    outputs?: string[]
    relations: string[]
    isClarificationAnswer?: boolean
    previousTaskId?: string
    answers?: SqlAgentClarificationAnswer[]
    isRefine?: boolean
    refineTaskId?: string
    interactionMode?: 'discuss' | 'generate'
    conversationTaskId?: string
  }

  function buildTaskCreateRequest(params: BuildPayloadParams): SqlAgentTaskCreateRequest {
    if (params.isClarificationAnswer) {
      if (!params.previousTaskId) {
        throw new Error('澄清续轮缺少 previousTaskId')
      }
      if (!frozenRoundInput.value) {
        throw new Error('澄清续轮缺少冻结输入快照')
      }
      const frozen = frozenRoundInput.value
      const req: SqlAgentTaskCreateRequest = {
        idempotencyKey: params.idempotencyKey,
        interactionMode: 'generate',
        draft: JSON.parse(JSON.stringify(frozen.draft)),
        tables: JSON.parse(JSON.stringify(frozen.tables)),
        requirements: JSON.parse(JSON.stringify(frozen.requirements)),
        relations: [...frozen.relations],
        previousTaskId: params.previousTaskId,
        answers: params.answers ? [...params.answers] : []
      }
      if (frozen.examples) {
        req.examples = { ...frozen.examples }
      }
      return req
    }

    const currentExamples = formatExamplesPayload(requestJson.value, responseJson.value)

    const requirements: SqlAgentRequirements = {
      businessLogic: params.businessLogic.trim(),
      inputs: params.inputs ? [...params.inputs] : [],
      outputs: params.outputs ? [...params.outputs] : []
    }

    const req: SqlAgentTaskCreateRequest = {
      idempotencyKey: params.idempotencyKey,
      draft: JSON.parse(JSON.stringify(params.draft)),
      tables: params.tables.map(t => ({ schema: t.schema, name: t.name })),
      requirements,
      relations: [...params.relations]
    }

    if (params.interactionMode) {
      req.interactionMode = params.interactionMode
    }

    if (currentExamples) {
      req.examples = currentExamples
    }

    if (params.conversationTaskId && !params.refineTaskId && !params.previousTaskId) {
      req.conversationTaskId = params.conversationTaskId
    } else if (params.isRefine && lastReadyTaskId.value && !params.conversationTaskId) {
      req.refineTaskId = lastReadyTaskId.value
    }

    return req
  }

  return {
    messages,
    composerText,
    requestJson,
    responseJson,
    lastReadyTaskId,
    lastConfirmedTaskId,
    isApplied,
    frozenRoundInput,
    requestJsonValidation,
    responseJsonValidation,
    requestJsonError,
    responseJsonError,
    areExamplesValid,
    addMessage,
    recordUserTurn,
    recordAssistantDiscussion,
    recordAssistantClarification,
    recordAssistantProposal,
    recordAssistantFailure,
    recordSystemMessage,
    markClarificationAnswered,
    startNewConversation,
    freezeInputForRound,
    buildTaskCreateRequest
  }
}
