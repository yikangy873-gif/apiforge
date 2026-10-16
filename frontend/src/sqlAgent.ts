import { ref, computed } from 'vue'
import type { Endpoint, EndpointInput, AgentContext, ParamRow, ResponseShape } from './types'
import {
  type SqlAgentStatus,
  type SqlAgentTask,
  type SqlAgentProposal,
  type SqlAgentDraftSubset,
  type SqlAgentTableSelection,
  type SqlAgentValidateResult,
  type SqlAgentExamples,
  createSqlAgentTask,
  getSqlAgentTask,
  cancelSqlAgentTask,
  validateSqlAgentTask,
  extractDraftSubset,
  extractGroovyScriptFromEnvelope,
  isDraftEndpointId
} from './api/sqlAgent'
import { ApiError } from './api/client'
import { createSqlAgentConversation, formatExamplesPayload, type ChatMessageAssistant } from './sqlAgentConversation'

export interface SqlAgentScope {
  appId: string
  endpointId: string
  datasourceId: string | null
}

export interface ImmutableFirstRoundSnapshot {
  draft: SqlAgentDraftSubset
  tables: SqlAgentTableSelection[]
  requirements: {
    businessLogic: string
    inputs: string[]
    outputs: string[]
  }
  relations: string[]
  examples?: SqlAgentExamples
  baseline: string
}

export interface PendingCreateRequest {
  key: string
  payload: {
    idempotencyKey: string
    interactionMode?: 'discuss' | 'generate'
    conversationTaskId?: string
    draft: SqlAgentDraftSubset
    tables: SqlAgentTableSelection[]
    requirements: { businessLogic: string; inputs: string[]; outputs: string[] }
    relations: string[]
    previousTaskId?: string
    answers?: { questionId: string; value: string }[]
    examples?: SqlAgentExamples
    refineTaskId?: string
  }
  inputsBaseline: string
  sourceSnapshot?: string
  isContinue: boolean
  answersSnapshot?: Record<string, string>
}


export interface SqlAgentControllerOptions {
  getCurrentForm?: () => EndpointInput
  getCurrentEndpoint?: () => Endpoint | null
  onApplySuccess?: (patch: SqlAgentValidateResult['configPatch']) => void
  onUpdateAgentContext?: (ctx: AgentContext) => void
}

function deepClone<T>(val: T): T {
  return JSON.parse(JSON.stringify(val))
}

function generateIdempotencyKey(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return `sql-agent-${Date.now()}-${Math.random().toString(36).slice(2, 9)}`
}

export function createSqlAgentController(options?: Partial<SqlAgentControllerOptions>) {
  // Local fallback references when options.getCurrentForm / getCurrentEndpoint are not provided (e.g. direct calls)
  const localForm = ref<EndpointInput | null>(null)
  const localEndpoint = ref<Endpoint | null>(null)

  // In-memory conversation state
  const conversation = createSqlAgentConversation()

  function getForm(): EndpointInput {
    if (options?.getCurrentForm) return options.getCurrentForm()
    if (localForm.value) return localForm.value
    throw new Error('EndpointInput is not available')
  }

  function getEndpoint(): Endpoint | null {
    if (options?.getCurrentEndpoint) return options.getCurrentEndpoint()
    return localEndpoint.value
  }

  // Scope & Sequence
  const currentScope = ref<SqlAgentScope>({ appId: '', endpointId: '', datasourceId: null })
  const seq = ref(0)
  const isOpen = ref(false)
  let activeAbortController: AbortController | null = null

  // Requirements fields
  const businessLogic = ref('')
  const inputsList = ref<string[]>([])
  const outputsList = ref<string[]>([])
  const relationsList = ref<string[]>([])

  // Uncommitted tag inputs
  const newInput = ref('')
  const newOutput = ref('')
  const newRelation = ref('')

  // Task & Proposal state
  const currentTaskId = ref('')
  const activeTask = ref<SqlAgentTask | null>(null)
  const isBusy = ref(false)
  const isCreating = ref(false)
  const cancelling = ref(false)
  const applying = ref(false)

  // Error state with code and requestId visibility
  const taskError = ref<string | null>(null)
  const taskErrorCode = ref<string | null>(null)
  const taskRequestId = ref<string | null>(null)
  const applyError = ref<string | null>(null)

  // Serial polling timer
  let pollTimeoutTimer: ReturnType<typeof setTimeout> | null = null

  // Clarification questions answers
  const clarificationAnswers = ref<Record<string, string>>({})
  const firstRoundSnapshot = ref<ImmutableFirstRoundSnapshot | null>(null)

  // Generation baseline saved at the moment create request is initiated (Defect 1 & 8)
  const generationBaseline = ref<string>('')
  // Baseline immutable bound to the active task
  const activeTaskBaseline = ref<string>('')
  const activeTaskSourceSnapshot = ref<string>('')

  // Pending create request saved before network call, retained across close in same scope (Defect 2 & 8)
  const pendingCreate = ref<PendingCreateRequest | null>(null)
  const lastIndeterminateCreate = computed(() => pendingCreate.value)

  // Active proposal tracking & expiration
  const activeProposal = ref<SqlAgentProposal | null>(null)
  const proposalTaskId = ref('')
  const proposalBaselineSnapshot = ref<string>('')
  const readySourceSnapshot = ref<string>('')
  const appliedBaselineSnapshot = ref<string>('')
  const hasNewerRoundStarted = ref<boolean>(false)
  const confirmedSourceSnapshot = ref<string>('')
  const hasUserEditedRequestJson = ref<boolean>(false)

  // Context sync tracking to distinguish external replacements vs internal updates (Defect 8)

  let lastEmittedContextStr = ''

  function isSameScope(a: SqlAgentScope, b: SqlAgentScope): boolean {
    return a.appId === b.appId && a.endpointId === b.endpointId && a.datasourceId === b.datasourceId
  }

  function captureSourceSnapshot(): string {
    const f = getForm()
    const ep = getEndpoint()
    return buildSourceSnapshotFromDraftAndTables(
      f.datasourceId,
      ep?.rowVersion ?? 0,
      f.selectedTables,
      extractDraftSubset(f, ep)
    )
  }

  function buildSourceSnapshotFromDraftAndTables(
    datasourceId: string | null,
    rowVersion: number | undefined,
    tables: { schema: string; name: string }[] | undefined,
    draft: SqlAgentDraftSubset | null | undefined
  ): string {
    return JSON.stringify({
      datasourceId,
      rowVersion,
      tables: (tables || []).map(t => ({ schema: t.schema, name: t.name })),
      draft: draft || null
    })
  }

  function canUseConversationLineage(): boolean {
    if (!conversation.lastConfirmedTaskId.value) return false
    if (!confirmedSourceSnapshot.value) return false
    return captureSourceSnapshot() === confirmedSourceSnapshot.value
  }

  function canRefine(): boolean {
    if (!conversation.lastReadyTaskId.value) return false
    if (conversation.isApplied.value) return false
    if (!readySourceSnapshot.value) return false
    return captureSourceSnapshot() === readySourceSnapshot.value
  }


  function stopPolling() {
    if (pollTimeoutTimer) {
      clearTimeout(pollTimeoutTimer)
      pollTimeoutTimer = null
    }
  }

  function abortPendingRequests() {
    if (activeAbortController) {
      activeAbortController.abort()
      activeAbortController = null
    }
  }

  function captureInputsBaseline(): string {
    const f = getForm()
    const ep = getEndpoint()
    const draftSub = extractDraftSubset(f, ep)
    const examples = formatExamplesPayload(conversation.requestJson.value, conversation.responseJson.value)
    return JSON.stringify({
      datasourceId: f.datasourceId,
      tables: f.selectedTables || [],
      businessLogic: businessLogic.value.trim(),
      inputs: inputsList.value,
      outputs: outputsList.value,
      relations: relationsList.value,
      draft: draftSub,
      examples
    })
  }

  /** Deep JSON serialization of the full form, scope, version, and local requirements (Defect 4) */
  function captureFullSnapshot(): string {
    const f = getForm()
    const ep = getEndpoint()
    const examples = formatExamplesPayload(conversation.requestJson.value, conversation.responseJson.value)
    return JSON.stringify({
      scope: currentScope.value,
      rowVersion: ep?.rowVersion ?? 0,
      form: f,
      businessLogic: businessLogic.value.trim(),
      inputs: inputsList.value,
      outputs: outputsList.value,
      relations: relationsList.value,
      examples
    })
  }

  function buildAgentContext(datasourceId: string | null): AgentContext | null {
    if (!datasourceId) return null
    return {
      schemaVersion: 1,
      datasourceId,
      requirements: {
        businessLogic: businessLogic.value.trim(),
        inputs: [...inputsList.value],
        outputs: [...outputsList.value]
      },
      relations: [...relationsList.value]
    }
  }

  function notifyContextUpdate(datasourceId: string | null) {
    const ctx = buildAgentContext(datasourceId)
    lastEmittedContextStr = JSON.stringify(ctx)
    if (ctx && options?.onUpdateAgentContext) {
      options.onUpdateAgentContext(ctx)
    }
  }

  function resetTransientState(targetContext?: AgentContext | null) {
    stopPolling()
    abortPendingRequests()
    seq.value++

    // Clear task & proposals
    currentTaskId.value = ''
    activeTask.value = null
    activeProposal.value = null
    proposalTaskId.value = ''
    proposalBaselineSnapshot.value = ''
    generationBaseline.value = ''
    activeTaskBaseline.value = ''
    firstRoundSnapshot.value = null
    clarificationAnswers.value = {}
    pendingCreate.value = null
    activeTaskSourceSnapshot.value = ''
    readySourceSnapshot.value = ''
    appliedBaselineSnapshot.value = ''
    hasNewerRoundStarted.value = false
    confirmedSourceSnapshot.value = ''
    hasUserEditedRequestJson.value = false

    // Reset conversation in-memory state
    conversation.startNewConversation()
    try {
      const f = getForm()
      if (f.jsonExample) {
        conversation.requestJson.value = f.jsonExample
      }
    } catch {
      // ignore
    }



    // Clear foreground locks and status flags
    isBusy.value = false
    isCreating.value = false
    cancelling.value = false
    applying.value = false

    // Clear error states
    taskError.value = null
    taskErrorCode.value = null
    taskRequestId.value = null
    applyError.value = null

    // Reset uncommitted tag inputs (Defect 5)
    newInput.value = ''
    newOutput.value = ''
    newRelation.value = ''

    // Restore requirements from targetContext or clear if null
    if (targetContext?.requirements) {
      businessLogic.value = targetContext.requirements.businessLogic || ''
      inputsList.value = [...(targetContext.requirements.inputs || [])]
      outputsList.value = [...(targetContext.requirements.outputs || [])]
      relationsList.value = [...(targetContext.relations || [])]
    } else {
      businessLogic.value = ''
      inputsList.value = []
      outputsList.value = []
      relationsList.value = []
    }
    lastEmittedContextStr = JSON.stringify(targetContext || null)
  }

  function newConversation() {
    stopPolling()
    abortPendingRequests()
    seq.value++

    currentTaskId.value = ''
    activeTask.value = null
    activeProposal.value = null
    proposalTaskId.value = ''
    proposalBaselineSnapshot.value = ''
    generationBaseline.value = ''
    activeTaskBaseline.value = ''
    firstRoundSnapshot.value = null
    clarificationAnswers.value = {}
    pendingCreate.value = null

    isBusy.value = false
    isCreating.value = false
    cancelling.value = false
    applying.value = false

    taskError.value = null
    taskErrorCode.value = null
    taskRequestId.value = null
    applyError.value = null

    newInput.value = ''
    newOutput.value = ''
    newRelation.value = ''

    businessLogic.value = ''
    inputsList.value = []
    outputsList.value = []
    relationsList.value = []

    activeTaskSourceSnapshot.value = ''
    readySourceSnapshot.value = ''
    appliedBaselineSnapshot.value = ''
    hasNewerRoundStarted.value = false
    confirmedSourceSnapshot.value = ''
    hasUserEditedRequestJson.value = false

    conversation.startNewConversation()
    try {
      const f = getForm()
      if (f.jsonExample) {
        conversation.requestJson.value = f.jsonExample
      }
    } catch {
      // ignore
    }
  }



  function switchScope(
    newScope: SqlAgentScope,
    initialAgentContext?: AgentContext | null
  ) {
    if (isSameScope(currentScope.value, newScope)) {
      return
    }

    currentScope.value = { ...newScope }
    resetTransientState(initialAgentContext)
  }

  function syncExternalAgentContext(
    externalContext: AgentContext | null | undefined,
    force = false
  ) {
    const normalized = externalContext || null
    const str = JSON.stringify(normalized)
    if (!force && str === lastEmittedContextStr) {
      return
    }

    resetTransientState(normalized)
  }

  function setOpen(openVal: boolean, form?: EndpointInput, ep?: Endpoint | null) {
    if (form) localForm.value = form
    if (ep !== undefined) localEndpoint.value = ep

    if (isOpen.value === openVal) return
    isOpen.value = openVal

    if (!openVal) {
      // Closing: abort pending requests, stop timer, invalidate sequence
      abortPendingRequests()
      stopPolling()
      seq.value++
      // Release foreground busy and creating flags so user can reopen without being stuck (Defect 2 & 8)
      isBusy.value = false
      isCreating.value = false
      cancelling.value = false
      applying.value = false
      // Note: pendingCreate and currentTaskId are preserved for same scope!
    } else {
      applyError.value = null
      // Reopening in same scope:
      // If there is a pendingCreate without confirmed taskId, do NOT poll old tasks! (Defect 8)
      if (pendingCreate.value && !currentTaskId.value) {
        // Ready for manual retry or new generation
        return
      }

      if (
        currentTaskId.value &&
        activeTask.value &&
        ['queued', 'preparing_context', 'understanding', 'generating', 'validating'].includes(
          activeTask.value.status
        )
      ) {
        isBusy.value = true
        schedulePoll(currentTaskId.value, seq.value)
      }
    }
  }

  function isProposalExpired(): boolean {
    if (!activeProposal.value) return false
    if (hasNewerRoundStarted.value) return true
    if (activeTask.value?.status === 'needs_clarification') return true
    if (conversation.composerText.value.trim().length > 0) return true
    if (!proposalBaselineSnapshot.value) return true
    return captureInputsBaseline() !== proposalBaselineSnapshot.value
  }

  function canDiscuss(statusData: SqlAgentStatus | null, text?: string): boolean {
    if (!isOpen.value) return false
    if (isBusy.value || cancelling.value || applying.value || isCreating.value) return false
    if (!statusData || statusData.enabled !== true) return false
    if (!statusData.csrfToken || !statusData.csrfToken.trim()) return false

    try {
      const ep = getEndpoint()
      const f = getForm()
      const effectiveEndpointId = currentScope.value.endpointId || ep?.id
      if (!effectiveEndpointId) return false
      if (ep?.id && !isDraftEndpointId(effectiveEndpointId) && ep.rowVersion === undefined) return false
      if (!f.datasourceId) return false
      const effectiveText = (text !== undefined && text !== '' ? text : conversation.composerText.value).trim() || businessLogic.value.trim()
      if (!effectiveText) return false
    } catch {
      return false
    }
    return true
  }

  function canConfirmAndGenerate(statusData: SqlAgentStatus | null, text?: string): boolean {
    if (!isOpen.value) return false
    if (isBusy.value || cancelling.value || applying.value || isCreating.value) return false
    if (!statusData || statusData.enabled !== true) return false
    if (!statusData.csrfToken || !statusData.csrfToken.trim()) return false

    try {
      const ep = getEndpoint()
      const f = getForm()
      const effectiveEndpointId = currentScope.value.endpointId || ep?.id
      if (!effectiveEndpointId) return false
      if (ep?.id && !isDraftEndpointId(effectiveEndpointId) && ep.rowVersion === undefined) return false
      if (!f.datasourceId) return false

      const effectiveText = (text !== undefined && text !== '' ? text : conversation.composerText.value).trim() || businessLogic.value.trim()
      const hasText = !!effectiveText
      const hasLineage = canUseConversationLineage()
      if (!hasText && !hasLineage) return false
    } catch {
      return false
    }
    return true
  }

  function canGenerate(statusData: SqlAgentStatus | null, text?: string): boolean {
    return canConfirmAndGenerate(statusData, text) || canDiscuss(statusData, text)
  }


  function schedulePoll(taskId: string, expectedSeq: number) {
    stopPolling()
    const targetScope = { ...currentScope.value }

    pollTimeoutTimer = setTimeout(async () => {
      if (
        expectedSeq !== seq.value ||
        !isOpen.value ||
        !isSameScope(currentScope.value, targetScope)
      ) {
        return
      }

      abortPendingRequests()
      const controller = new AbortController()
      activeAbortController = controller

      try {
        const polled = await getSqlAgentTask(
          targetScope.appId,
          targetScope.endpointId,
          taskId,
          { signal: controller.signal }
        )

        if (
          expectedSeq !== seq.value ||
          !isOpen.value ||
          !isSameScope(currentScope.value, targetScope)
        ) {
          return
        }

        activeTask.value = polled

        if (polled.status === 'discussed') {
          stopPolling()
          isBusy.value = false
          conversation.recordAssistantDiscussion(polled.id, polled.result?.message || '')
          confirmedSourceSnapshot.value = activeTaskSourceSnapshot.value
        } else if (polled.status === 'ready' && polled.result?.proposal) {
          stopPolling()
          activeProposal.value = polled.result.proposal
          proposalTaskId.value = polled.id
          hasNewerRoundStarted.value = false
          // Use activeTaskBaseline bound when task was created (Defect 1 & 8)
          proposalBaselineSnapshot.value = activeTaskBaseline.value
          readySourceSnapshot.value = activeTaskSourceSnapshot.value
          conversation.recordAssistantProposal(polled.id, polled.result.proposal)
          confirmedSourceSnapshot.value = activeTaskSourceSnapshot.value
          isBusy.value = false
        } else if (polled.status === 'needs_clarification') {
          stopPolling()
          isBusy.value = false
          confirmedSourceSnapshot.value = activeTaskSourceSnapshot.value
          clarificationAnswers.value = {}
          for (const q of polled.result?.questions || []) {
            clarificationAnswers.value[q.id] = ''
          }
          conversation.recordAssistantClarification(polled.id, polled.result?.questions || [])
        } else if (

          ['failed', 'cancelled', 'timed_out', 'interrupted'].includes(polled.status)
        ) {
          stopPolling()
          isBusy.value = false
          taskError.value = polled.errorMessage || `任务已结束 (${polled.status})`
          taskErrorCode.value = polled.errorCode || null
          conversation.recordAssistantFailure(polled.id, taskError.value)
        } else {
          // In-progress: schedule next serial poll
          schedulePoll(taskId, expectedSeq)
        }
      } catch (err: unknown) {
        if (
          expectedSeq !== seq.value ||
          !isOpen.value ||
          !isSameScope(currentScope.value, targetScope)
        ) {
          return
        }
        stopPolling()
        isBusy.value = false
        const apiErr = err instanceof ApiError ? err : null
        taskError.value = (err instanceof Error ? err.message : String(err)) || '轮询任务状态失败'
        taskErrorCode.value = apiErr?.code || null
        taskRequestId.value = apiErr?.requestId || null
      } finally {
        if (activeAbortController === controller) {
          activeAbortController = null
        }
      }
    }, 1000)
  }

  function retryPolling(statusData: SqlAgentStatus | null) {
    if (!currentTaskId.value || isBusy.value || cancelling.value) return
    if (!statusData || statusData.enabled !== true || !statusData.csrfToken) return
    taskError.value = null
    taskErrorCode.value = null
    taskRequestId.value = null
    isBusy.value = true
    const thisSeq = ++seq.value
    schedulePoll(currentTaskId.value, thisSeq)
  }

  async function retryPendingCreate(statusData: SqlAgentStatus | null) {
    if (!pendingCreate.value) return
    if (!canGenerate(statusData)) return

    const pending = pendingCreate.value
    await executeCreateWithPayload(
      deepClone(pending.payload),
      pending.inputsBaseline,
      pending.isContinue,
      pending.sourceSnapshot
    )
  }

  async function executeCreateWithPayload(
    payload: PendingCreateRequest['payload'],
    taskBaseline: string,
    isContinue: boolean,
    sourceSnapshotOverride?: string
  ) {
    stopPolling()
    abortPendingRequests()

    // Archive clarification answers snapshot to corresponding historical message before currentTaskId is cleared
    if (isContinue && payload.previousTaskId && payload.answers && payload.answers.length > 0) {
      const prevId = payload.previousTaskId
      const targetMsg = conversation.messages.value.find(
        m => m.role === 'assistant' && (m as ChatMessageAssistant).taskId === prevId
      ) as ChatMessageAssistant | undefined
      const existingAnswers = targetMsg?.answeredQuestions
      const answersMap: Record<string, string> = { ...(existingAnswers || {}) }

      for (const ans of payload.answers) {
        if (existingAnswers && existingAnswers[ans.questionId] !== undefined) {
          continue
        }
        const frozenRaw = pendingCreate.value?.answersSnapshot?.[ans.questionId]
        const currentRaw = clarificationAnswers.value[ans.questionId]
        let rawText: string | undefined
        if (frozenRaw !== undefined && frozenRaw.trim() === ans.value) {
          rawText = frozenRaw
        } else if (currentRaw !== undefined && currentRaw.trim() === ans.value) {
          rawText = currentRaw
        } else {
          rawText = frozenRaw ?? currentRaw ?? ans.value
        }
        answersMap[ans.questionId] = (rawText !== undefined && rawText !== '') ? rawText : ans.value
      }
      conversation.markClarificationAnswered(prevId, answersMap)
    } else if (!isContinue && currentTaskId.value) {
      const prevId = currentTaskId.value
      const targetMsg = conversation.messages.value.find(
        m => m.role === 'assistant' && (m as ChatMessageAssistant).taskId === prevId
      ) as ChatMessageAssistant | undefined
      if (targetMsg && targetMsg.status === 'needs_clarification' && !targetMsg.answeredQuestions) {
        const hasAnyInput = Object.values(clarificationAnswers.value).some(v => v !== undefined && v !== '')
        if (hasAnyInput) {
          conversation.markClarificationAnswered(prevId, deepClone(clarificationAnswers.value))
        }
      }
    }

    // New create isolates and clears previous task ID immediately (Defect 8)
    currentTaskId.value = ''
    activeTask.value = null
    hasNewerRoundStarted.value = true
    conversation.isApplied.value = false
    appliedBaselineSnapshot.value = ''

    taskError.value = null
    taskErrorCode.value = null
    taskRequestId.value = null
    applyError.value = null
    isBusy.value = true
    isCreating.value = true

    const thisSeq = ++seq.value
    const targetScope = { ...currentScope.value }

    const ep = getEndpoint()
    const taskSourceSnapshot = sourceSnapshotOverride || buildSourceSnapshotFromDraftAndTables(
      targetScope.datasourceId,
      ep?.rowVersion ?? 0,
      payload.tables,
      payload.draft
    )

    // Save pending create and baseline before network call (Defect 1, 2 & 8)
    pendingCreate.value = {
      key: payload.idempotencyKey,
      payload: deepClone(payload),
      inputsBaseline: taskBaseline,
      sourceSnapshot: taskSourceSnapshot,
      isContinue,
      answersSnapshot: deepClone(clarificationAnswers.value)
    }
    generationBaseline.value = taskBaseline
    activeTaskSourceSnapshot.value = taskSourceSnapshot

    const controller = new AbortController()
    activeAbortController = controller

    try {
      const task = await createSqlAgentTask(
        targetScope.appId,
        targetScope.endpointId,
        payload,
        { signal: controller.signal }
      )

      if (
        thisSeq !== seq.value ||
        !isOpen.value ||
        !isSameScope(currentScope.value, targetScope)
      ) {
        return
      }

      // Result confirmed from server
      isCreating.value = false
      pendingCreate.value = null
      currentTaskId.value = task.id
      activeTask.value = task
      // Bind this task to its immutable generation baseline (Defect 8)
      activeTaskBaseline.value = taskBaseline
      activeTaskSourceSnapshot.value = taskSourceSnapshot
      // Clear composer text ONLY after confirmed successful creation
      conversation.composerText.value = ''
      if (isContinue) {
        clarificationAnswers.value = {}
      }

      if (task.status === 'discussed') {
        conversation.recordAssistantDiscussion(task.id, task.result?.message || '')
        confirmedSourceSnapshot.value = taskSourceSnapshot
        isBusy.value = false
      } else if (task.status === 'ready' && task.result?.proposal) {
        activeProposal.value = task.result.proposal
        proposalTaskId.value = task.id
        hasNewerRoundStarted.value = false
        proposalBaselineSnapshot.value = taskBaseline
        readySourceSnapshot.value = taskSourceSnapshot
        confirmedSourceSnapshot.value = taskSourceSnapshot
        conversation.recordAssistantProposal(task.id, task.result.proposal)
        isBusy.value = false
      } else if (task.status === 'needs_clarification') {
        confirmedSourceSnapshot.value = taskSourceSnapshot
        clarificationAnswers.value = {}
        for (const q of task.result?.questions || []) {
          clarificationAnswers.value[q.id] = ''
        }
        conversation.recordAssistantClarification(task.id, task.result?.questions || [])
        isBusy.value = false
      } else if (['failed', 'cancelled', 'timed_out', 'interrupted'].includes(task.status)) {
        taskError.value = task.errorMessage || `任务处理失败 (${task.status})`
        taskErrorCode.value = task.errorCode || null
        conversation.recordAssistantFailure(task.id, taskError.value)
        isBusy.value = false
      } else {
        // In-progress: schedule serial polling
        schedulePoll(task.id, thisSeq)
      }

    } catch (err: unknown) {
      if (
        thisSeq !== seq.value ||
        !isOpen.value ||
        !isSameScope(currentScope.value, targetScope)
      ) {
        return
      }

      isBusy.value = false
      isCreating.value = false
      const apiErr = err instanceof ApiError ? err : null
      taskError.value = (err instanceof Error ? err.message : String(err)) || '发起任务失败'
      taskErrorCode.value = apiErr?.code || null
      taskRequestId.value = apiErr?.requestId || null

      // Check if error is indeterminate (timeout, network error, 503, 504, SQL_AGENT_UNAVAILABLE)
      const isIndeterminate =
        apiErr
          ? apiErr.code === 'REQUEST_TIMEOUT' ||
            apiErr.code === 'NETWORK_ERROR' ||
            apiErr.status === 0 ||
            apiErr.status === 503 ||
            apiErr.status === 504 ||
            apiErr.code === 'SQL_AGENT_UNAVAILABLE' ||
            apiErr.code === 'GATEWAY_TIMEOUT'
          : err instanceof TypeError

      if (!isIndeterminate) {
        pendingCreate.value = null
      }
    } finally {
      if (activeAbortController === controller) {
        activeAbortController = null
      }
    }
  }

  async function generateTask(
    arg1?: EndpointInput | SqlAgentStatus | null,
    arg2?: Endpoint | boolean | { isContinue?: boolean; isRefine?: boolean } | null,
    arg3?: SqlAgentStatus | boolean | null,
    arg4?: boolean,
    arg5?: boolean
  ) {
    let form: EndpointInput
    let ep: Endpoint | null
    let statusData: SqlAgentStatus | null
    let isContinue = false
    let isRefine = false

    // Signature disambiguation
    if (arg1 && typeof arg1 === 'object' && ('datasourceId' in arg1 || 'method' in arg1)) {
      form = arg1 as EndpointInput
      localForm.value = form
      ep = (arg2 as Endpoint | null) ?? null
      localEndpoint.value = ep
      statusData = (arg3 as SqlAgentStatus | null) ?? null
      isContinue = !!arg4
      isRefine = !!arg5
    } else {
      statusData = (arg1 as SqlAgentStatus | null) ?? null
      if (typeof arg2 === 'boolean') {
        isContinue = arg2
        isRefine = typeof arg3 === 'boolean' ? arg3 : false
      } else if (arg2 && typeof arg2 === 'object' && ('isContinue' in arg2 || 'isRefine' in arg2)) {
        const flags = arg2 as { isContinue?: boolean; isRefine?: boolean }
        isContinue = !!flags.isContinue
        isRefine = !!flags.isRefine
      } else {
        isContinue = false
        isRefine = false
      }
      form = getForm()
      ep = getEndpoint()
    }

    if (!canGenerate(statusData)) return
    const effectiveEndpointId = currentScope.value.endpointId || ep?.id
    if (!effectiveEndpointId || !currentScope.value.appId) return

    if (!currentScope.value.endpointId && ep?.id) {
      currentScope.value.endpointId = ep.id
    }

    // If composerText is set and businessLogic is empty, sync from composerText
    if (!businessLogic.value.trim() && conversation.composerText.value.trim()) {
      businessLogic.value = conversation.composerText.value.trim()
    }

    const currentBaseline = captureInputsBaseline()

    let payload: PendingCreateRequest['payload']

    if (isContinue) {
      if (!firstRoundSnapshot.value) {
        taskError.value = '首轮输入快照丢失，请重新生成任务'
        isBusy.value = false
        return
      }

      if (currentBaseline !== firstRoundSnapshot.value.baseline) {
        taskError.value = '工作台草稿或需求已发生修改，已无法继续旧任务澄清，请点击重新生成'
        isBusy.value = false
        return
      }

      const questions = activeTask.value?.result?.questions || []
      const answersArray: { questionId: string; value: string }[] = []
      for (const q of questions) {
        const val = (clarificationAnswers.value[q.id] || '').trim()
        if (!val) {
          taskError.value = '请回答所有澄清问题'
          isBusy.value = false
          return
        }
        answersArray.push({ questionId: q.id, value: val })
      }

      // Check if we can reuse exact payload from previous pending continuation (Defect 8)
      const currentAnswersSnapshot = JSON.stringify(clarificationAnswers.value)
      const savedAnswersSnapshot = JSON.stringify(pendingCreate.value?.answersSnapshot || {})
      if (
        pendingCreate.value &&
        pendingCreate.value.isContinue &&
        pendingCreate.value.inputsBaseline === currentBaseline &&
        currentAnswersSnapshot === savedAnswersSnapshot
      ) {
        payload = deepClone(pendingCreate.value.payload)
      } else {
        payload = {
          idempotencyKey: generateIdempotencyKey(),
          interactionMode: 'generate',
          draft: deepClone(firstRoundSnapshot.value.draft),
          tables: deepClone(firstRoundSnapshot.value.tables),
          requirements: deepClone(firstRoundSnapshot.value.requirements),
          relations: deepClone(firstRoundSnapshot.value.relations),
          previousTaskId: currentTaskId.value,
          answers: answersArray
        }
        if (firstRoundSnapshot.value.examples) {
          payload.examples = deepClone(firstRoundSnapshot.value.examples)
        }
      }
    } else {
      // Fresh generation or refine
      const currentExamples = formatExamplesPayload(conversation.requestJson.value, conversation.responseJson.value)
      // Check if we can reuse exact payload from indeterminate failure (Defect 2 & 8)
      if (
        pendingCreate.value &&
        !pendingCreate.value.isContinue &&
        pendingCreate.value.payload.interactionMode !== 'discuss' &&
        pendingCreate.value.inputsBaseline === currentBaseline
      ) {
        payload = deepClone(pendingCreate.value.payload)
      } else {
        const draft = extractDraftSubset(form, ep)
        const tables = (form.selectedTables || []).map(t => ({ schema: t.schema, name: t.name }))
        const requirements = {
          businessLogic: businessLogic.value.trim(),
          inputs: [...inputsList.value],
          outputs: [...outputsList.value]
        }
        const relations = [...relationsList.value]

        firstRoundSnapshot.value = {
          draft: deepClone(draft),
          tables: deepClone(tables),
          requirements: deepClone(requirements),
          relations: deepClone(relations),
          examples: currentExamples ? deepClone(currentExamples) : undefined,
          baseline: currentBaseline
        }

        payload = {
          idempotencyKey: generateIdempotencyKey(),
          interactionMode: 'generate',
          draft,
          tables,
          requirements,
          relations
        }
        if (canUseConversationLineage()) {
          payload.conversationTaskId = conversation.lastConfirmedTaskId.value
        } else {
          conversation.lastConfirmedTaskId.value = ''
          confirmedSourceSnapshot.value = ''
        }
        if (currentExamples) {
          payload.examples = currentExamples
        }
        if (isRefine && canRefine()) {
          delete payload.conversationTaskId
          payload.refineTaskId = conversation.lastReadyTaskId.value
        }
      }
    }

    conversation.freezeInputForRound({
      draft: deepClone(payload.draft),
      tables: deepClone(payload.tables),
      requirements: deepClone(payload.requirements),
      relations: deepClone(payload.relations),
      examples: payload.examples ? deepClone(payload.examples) : undefined,
      baseline: currentBaseline
    })

    await executeCreateWithPayload(payload, currentBaseline, isContinue)
  }

  async function discussTask(
    textArg?: string | SqlAgentStatus | null,
    statusArg?: SqlAgentStatus | null
  ) {
    let text = ''
    let statusData: SqlAgentStatus | null = null

    if (typeof textArg === 'string') {
      text = textArg
      statusData = statusArg ?? null
    } else {
      statusData = (textArg as SqlAgentStatus | null) ?? null
      text = conversation.composerText.value
    }

    const candidateText = (text !== undefined && text !== '' ? text : conversation.composerText.value).trim() || businessLogic.value.trim()
    if (!candidateText) return
    if (!canDiscuss(statusData, candidateText)) return

    const ep = getEndpoint()
    const form = getForm()
    const effectiveEndpointId = currentScope.value.endpointId || ep?.id
    if (!effectiveEndpointId || !currentScope.value.appId) return

    if (!currentScope.value.endpointId && ep?.id) {
      currentScope.value.endpointId = ep.id
    }

    businessLogic.value = candidateText

    const currentBaseline = captureInputsBaseline()
    const isReusingPending = !!(
      pendingCreate.value &&
      !pendingCreate.value.isContinue &&
      pendingCreate.value.payload.interactionMode === 'discuss' &&
      pendingCreate.value.inputsBaseline === currentBaseline
    )

    if (!isReusingPending) {
      conversation.recordUserTurn(candidateText, {
        requestJson: conversation.requestJson.value,
        responseJson: conversation.responseJson.value
      })
    }

    hasNewerRoundStarted.value = true

    let payload: PendingCreateRequest['payload']
    if (isReusingPending && pendingCreate.value) {
      payload = deepClone(pendingCreate.value.payload)
    } else {
      const currentExamples = formatExamplesPayload(conversation.requestJson.value, conversation.responseJson.value)
      const draft = extractDraftSubset(form, ep)
      const tables = (form.selectedTables || []).map(t => ({ schema: t.schema, name: t.name }))
      const requirements = {
        businessLogic: candidateText,
        inputs: [...inputsList.value],
        outputs: [...outputsList.value]
      }
      const relations = [...relationsList.value]

      payload = {
        idempotencyKey: generateIdempotencyKey(),
        interactionMode: 'discuss',
        draft,
        tables,
        requirements,
        relations
      }

      if (canUseConversationLineage()) {
        payload.conversationTaskId = conversation.lastConfirmedTaskId.value
      } else {
        conversation.lastConfirmedTaskId.value = ''
        confirmedSourceSnapshot.value = ''
      }

      if (currentExamples) {
        payload.examples = currentExamples
      }
    }

    await executeCreateWithPayload(payload, currentBaseline, false)
  }

  async function confirmAndGenerateTask(
    textArg?: string | SqlAgentStatus | null,
    statusArg?: SqlAgentStatus | null
  ) {
    let text = ''
    let statusData: SqlAgentStatus | null = null

    if (typeof textArg === 'string') {
      text = textArg
      statusData = statusArg ?? null
    } else {
      statusData = (textArg as SqlAgentStatus | null) ?? null
      text = conversation.composerText.value
    }

    const hasLineage = canUseConversationLineage()
    let logicToSend = (text !== undefined && text !== '' ? text : conversation.composerText.value).trim()

    if (!logicToSend) {
      if (hasLineage) {
        logicToSend = '根据以上讨论生成 SQL 和返回配置'
      } else if (businessLogic.value.trim()) {
        logicToSend = businessLogic.value.trim()
      } else {
        return
      }
    }

    if (!canConfirmAndGenerate(statusData, logicToSend)) return

    const ep = getEndpoint()
    const form = getForm()
    const effectiveEndpointId = currentScope.value.endpointId || ep?.id
    if (!effectiveEndpointId || !currentScope.value.appId) return

    if (!currentScope.value.endpointId && ep?.id) {
      currentScope.value.endpointId = ep.id
    }

    businessLogic.value = logicToSend

    const currentBaseline = captureInputsBaseline()
    const isReusingPending = !!(
      pendingCreate.value &&
      !pendingCreate.value.isContinue &&
      pendingCreate.value.payload.interactionMode === 'generate' &&
      pendingCreate.value.inputsBaseline === currentBaseline
    )

    if (!isReusingPending) {
      conversation.recordUserTurn(logicToSend, {
        requestJson: conversation.requestJson.value,
        responseJson: conversation.responseJson.value
      })
    }

    hasNewerRoundStarted.value = true

    let payload: PendingCreateRequest['payload']
    if (isReusingPending && pendingCreate.value) {
      payload = deepClone(pendingCreate.value.payload)
    } else {
      const currentExamples = formatExamplesPayload(conversation.requestJson.value, conversation.responseJson.value)
      const draft = extractDraftSubset(form, ep)
      const tables = (form.selectedTables || []).map(t => ({ schema: t.schema, name: t.name }))
      const requirements = {
        businessLogic: logicToSend,
        inputs: [...inputsList.value],
        outputs: [...outputsList.value]
      }
      const relations = [...relationsList.value]

      firstRoundSnapshot.value = {
        draft: deepClone(draft),
        tables: deepClone(tables),
        requirements: deepClone(requirements),
        relations: deepClone(relations),
        examples: currentExamples ? deepClone(currentExamples) : undefined,
        baseline: currentBaseline
      }

      payload = {
        idempotencyKey: generateIdempotencyKey(),
        interactionMode: 'generate',
        draft,
        tables,
        requirements,
        relations
      }

      if (hasLineage) {
        payload.conversationTaskId = conversation.lastConfirmedTaskId.value
      } else {
        conversation.lastConfirmedTaskId.value = ''
        confirmedSourceSnapshot.value = ''
      }

      if (currentExamples) {
        payload.examples = currentExamples
      }
    }

    conversation.freezeInputForRound({
      draft: deepClone(payload.draft),
      tables: deepClone(payload.tables),
      requirements: deepClone(payload.requirements),
      relations: deepClone(payload.relations),
      examples: payload.examples ? deepClone(payload.examples) : undefined,
      baseline: currentBaseline
    })

    await executeCreateWithPayload(payload, currentBaseline, false)
  }

  async function refineTask(statusData?: SqlAgentStatus | null) {
    return generateTask(statusData, { isContinue: false, isRefine: true })
  }


  async function cancelTask(): Promise<void> {
    if (cancelling.value) return // prevent double-click

    // Distinguish create in-flight vs known remote task (Defect 8)
    if (isCreating.value) {
      // Create request is waiting for taskId: stop waiting locally, do NOT cancel previous task!
      abortPendingRequests()
      seq.value++
      isBusy.value = false
      isCreating.value = false
      return
    }

    if (!currentTaskId.value || !currentScope.value.appId || !currentScope.value.endpointId) return

    cancelling.value = true
    stopPolling()
    abortPendingRequests()
    const thisCancelSeq = ++seq.value
    const targetScope = { ...currentScope.value }
    const taskIdToCancel = currentTaskId.value

    activeProposal.value = null
    proposalTaskId.value = ''
    proposalBaselineSnapshot.value = ''

    const controller = new AbortController()
    activeAbortController = controller

    try {
      await cancelSqlAgentTask(
        targetScope.appId,
        targetScope.endpointId,
        taskIdToCancel,
        { signal: controller.signal }
      )
      // Check seq/open/scope to prevent callback contamination (Defect 3)
      if (
        thisCancelSeq !== seq.value ||
        !isOpen.value ||
        !isSameScope(currentScope.value, targetScope)
      ) {
        return
      }
      isBusy.value = false
      cancelling.value = false
      if (activeTask.value) {
        activeTask.value = { ...activeTask.value, status: 'cancelled' }
      }
    } catch (err: unknown) {
      if (
        thisCancelSeq !== seq.value ||
        !isOpen.value ||
        !isSameScope(currentScope.value, targetScope)
      ) {
        return
      }
      cancelling.value = false
      const apiErr = err instanceof ApiError ? err : null
      const msg = (err instanceof Error ? err.message : String(err)) || '网络错误，请重试'
      taskError.value = `取消任务失败: ${msg}`
      taskErrorCode.value = apiErr?.code || null
      taskRequestId.value = apiErr?.requestId || null
    } finally {
      if (activeAbortController === controller) {
        activeAbortController = null
      }
    }
  }

  async function applyProposal(formArg?: EndpointInput, epArg?: Endpoint | null): Promise<boolean> {
    if (formArg) localForm.value = formArg
    if (epArg !== undefined) localEndpoint.value = epArg

    const ep = getEndpoint()
    const form = getForm()
    const effectiveEndpointId = currentScope.value.endpointId || ep?.id
    if (!activeProposal.value || !effectiveEndpointId || !currentScope.value.appId) return false
    if (isProposalExpired() || applying.value || isBusy.value || cancelling.value) {
      return false
    }

    if (!currentScope.value.endpointId && ep?.id) {
      currentScope.value.endpointId = ep.id
    }

    applyError.value = null
    applying.value = true

    // Step 1: Deep snapshot before validate call (Defect 4)
    const fullSnapshotBefore = captureFullSnapshot()
    const draftSubset = extractDraftSubset(form, ep)
    const tables = (form.selectedTables || []).map(t => ({ schema: t.schema, name: t.name }))

    const thisValidateSeq = ++seq.value
    const targetScope = { ...currentScope.value }
    const taskId = proposalTaskId.value

    const controller = new AbortController()
    activeAbortController = controller

    try {
      const validateRes = await validateSqlAgentTask(
        targetScope.appId,
        targetScope.endpointId,
        taskId,
        { draft: draftSubset, tables },
        { signal: controller.signal }
      )

      if (
        thisValidateSeq !== seq.value ||
        !isOpen.value ||
        !isSameScope(currentScope.value, targetScope)
      ) {
        return false
      }

      if (!validateRes.canApply) {
        applyError.value = '服务端校验未通过，该提案无法直接应用至当前工作台。'
        return false
      }

      // Step 2: Fresh deep snapshot after validate using latest references (Defect 4)
      const fullSnapshotAfter = captureFullSnapshot()
      if (fullSnapshotBefore !== fullSnapshotAfter) {
        applyError.value = '在验证期间工作台草稿或需求已发生修改，冲突已阻止应用，请确认后再试。'
        return false
      }

      // Step 3: Validate server-provided configPatch strictly
      const proposalEnvelopeScript = extractGroovyScriptFromEnvelope(activeProposal.value?.responseContract?.envelope)
      const hasGroovyProposal = !!proposalEnvelopeScript || (activeProposal.value?.responseContract?.envelope?.json?.includes('groovy-response.v1') ?? false)
      if (hasGroovyProposal) {
        const patchScript = validateRes.configPatch.responseScript
        const patchEncoding = validateRes.configPatch.responseEncoding
        if (!patchScript || typeof patchScript !== 'string' || !patchScript.trim() || patchEncoding !== 'structured') {
          applyError.value = '服务端未提供验证脚本或结构化编码配置，无法应用未验证的转换。'
          return false
        }
      }

      const patch = { ...validateRes.configPatch }

      conversation.isApplied.value = true
      if (options?.onApplySuccess) {
        options.onApplySuccess(patch)
      }
      appliedBaselineSnapshot.value = captureInputsBaseline()

      return true
    } catch (err: unknown) {
      if (
        thisValidateSeq !== seq.value ||
        !isOpen.value ||
        !isSameScope(currentScope.value, targetScope)
      ) {
        return false
      }
      const msg = err instanceof Error ? err.message : String(err)
      applyError.value = msg || '验证或应用失败'
      return false
    } finally {
      // Guard finally against unlocking a newer validate in a different scope (Defect 3)
      if (thisValidateSeq === seq.value && isSameScope(currentScope.value, targetScope)) {
        applying.value = false
      }
      if (activeAbortController === controller) {
        activeAbortController = null
      }
    }
  }

  function addInput(val: string, datasourceId: string | null) {
    const trimmed = val.trim()
    if (trimmed && !inputsList.value.includes(trimmed)) {
      inputsList.value.push(trimmed)
      notifyContextUpdate(datasourceId)
    }
  }

  function removeInput(idx: number, datasourceId: string | null) {
    inputsList.value.splice(idx, 1)
    notifyContextUpdate(datasourceId)
  }

  function addOutput(val: string, datasourceId: string | null) {
    const trimmed = val.trim()
    if (trimmed && !outputsList.value.includes(trimmed)) {
      outputsList.value.push(trimmed)
      notifyContextUpdate(datasourceId)
    }
  }

  function removeOutput(idx: number, datasourceId: string | null) {
    outputsList.value.splice(idx, 1)
    notifyContextUpdate(datasourceId)
  }

  function addRelation(val: string, datasourceId: string | null) {
    const trimmed = val.trim()
    if (trimmed && !relationsList.value.includes(trimmed)) {
      relationsList.value.push(trimmed)
      notifyContextUpdate(datasourceId)
    }
  }

  function removeRelation(idx: number, datasourceId: string | null) {
    relationsList.value.splice(idx, 1)
    notifyContextUpdate(datasourceId)
  }

  function onBusinessLogicInput(datasourceId: string | null) {
    notifyContextUpdate(datasourceId)
  }

  function dispose() {
    setOpen(false)
    abortPendingRequests()
    stopPolling()
    seq.value++
  }

  function setRequestJson(val: string) {
    hasUserEditedRequestJson.value = true
    conversation.requestJson.value = val
  }

  return {
    // State
    currentScope,
    seq,
    isOpen,
    businessLogic,
    inputsList,
    outputsList,
    relationsList,
    newInput,
    newOutput,
    newRelation,
    currentTaskId,
    activeTask,
    isBusy,
    isCreating,
    cancelling,
    applying,
    taskError,
    taskErrorCode,
    taskRequestId,
    applyError,
    clarificationAnswers,
    firstRoundSnapshot,
    generationBaseline,
    activeTaskBaseline,
    pendingCreate,
    lastIndeterminateCreate,
    activeProposal,
    proposalTaskId,
    proposalBaselineSnapshot,
    appliedBaselineSnapshot,
    hasNewerRoundStarted,
    confirmedSourceSnapshot,
    hasUserEditedRequestJson,
    conversation,

    // Methods
    switchScope,
    syncExternalAgentContext,
    setOpen,
    isProposalExpired,
    canGenerate,
    canDiscuss,
    canConfirmAndGenerate,
    canUseConversationLineage,
    canRefine,
    newConversation,
    discussTask,
    confirmAndGenerateTask,
    generateTask,
    refineTask,
    retryPendingCreate,
    retryPolling,
    cancelTask,
    applyProposal,
    addInput,
    removeInput,
    addOutput,
    removeOutput,
    addRelation,
    removeRelation,
    onBusinessLogicInput,
    buildAgentContext,
    stopPolling,
    abortPendingRequests,
    captureInputsBaseline,
    captureFullSnapshot,
    setRequestJson,
    dispose
  }
}
