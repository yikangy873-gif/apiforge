import { ApiError } from './client'
import type { EndpointInput, Endpoint, ParamRow, ResponseShape, HttpMethod } from '../types'

function apiBase(): string {
  const configured = import.meta.env.VITE_API_BASE
  if (typeof configured === 'string' && configured.length > 0) return configured.replace(/\/$/, '')
  if (typeof window === 'undefined') return 'http://127.0.0.1:18080'
  return ''
}

export interface SqlAgentModelInfo {
  id: string
  name: string
}

export interface SqlAgentStatus {
  enabled: boolean
  mode?: string
  csrfToken?: string
  consentRequired?: boolean
  message?: string
  consoleUrl?: string
  models?: SqlAgentModelInfo[]
  errorCode?: string | null
  requestId?: string | null
}

export interface SqlAgentDraftSubset {
  mode: 'script'
  method: HttpMethod
  datasourceId: string | null
  rowVersion: number
  sql: string
  params: ParamRow[]
  jsonExample: string
  responseShape: ResponseShape
  responseTemplate: string
  responseEncoding: 'legacy' | 'structured'
  responseScript?: string
}

export interface SqlAgentTableSelection {
  schema: string
  name: string
}

export interface SqlAgentRequirements {
  businessLogic: string
  inputs: string[]
  outputs: string[]
}

export interface SqlAgentClarificationAnswer {
  questionId: string
  value: string
}

export interface SqlAgentClarificationQuestion {
  id: string
  text: string
  question?: string
}

export interface SqlAgentExamples {
  requestJson?: string
  responseJson?: string
}

export interface SqlAgentTaskCreateRequest {
  idempotencyKey: string
  interactionMode?: 'discuss' | 'generate'
  conversationTaskId?: string
  draft: SqlAgentDraftSubset
  tables: SqlAgentTableSelection[]
  requirements: SqlAgentRequirements
  relations: string[]
  previousTaskId?: string
  answers?: SqlAgentClarificationAnswer[]
  examples?: SqlAgentExamples
  refineTaskId?: string
}

export interface SqlAgentProposalParameter {
  name: string
  valueType: string
  required: boolean
  nullable: boolean
  requestPath?: string | null
  itemType?: string | null
  defaultValue?: unknown
}

export interface SqlAgentProposal {
  sql: string
  parameters: SqlAgentProposalParameter[]
  requestExample: { json: string }
  responseContract: {
    shape: ResponseShape
    fields: { name: string; valueType: string }[]
    envelope: { json: string } | null
  }
  outputFields: string[]
  usedTables: { schema: string; name: string }[]
  changeSummary: string[]
}

export interface SqlAgentTask {
  id: string
  clientId?: string
  tenantId?: string
  actorId?: string
  resourceRef?: string
  agentId?: string
  status:
    | 'queued'
    | 'preparing_context'
    | 'understanding'
    | 'generating'
    | 'validating'
    | 'needs_clarification'
    | 'ready'
    | 'discussed'
    | 'failed'
    | 'cancelled'
    | 'timed_out'
    | 'interrupted'
  contextTables?: { schema: string; name: string; columnCount?: number }[]
  errorCode?: string | null
  errorMessage?: string | null
  validation?: {
    staticChecksPassed: boolean
    runtimeVerified: boolean
    scope: string
  }
  result?: {
    status: 'needs_clarification' | 'proposed' | 'discussed'
    message?: string
    questions?: SqlAgentClarificationQuestion[]
    requirements?: {
      businessLogic: string
      relations: string[]
      inputs: string[]
      outputs: string[]
    }
    assumptions?: string[]
    proposal?: SqlAgentProposal
  }
}


export interface SqlAgentValidateRequest {
  draft: SqlAgentDraftSubset
  tables: SqlAgentTableSelection[]
}

export interface SqlAgentValidateResult {
  canApply: boolean
  configPatch: {
    sql: string
    params: ParamRow[]
    jsonExample: string
    responseShape: ResponseShape
    responseTemplate: string
    responseEncoding?: 'legacy' | 'structured'
    responseScript?: string
  }
  outputFields: string[]
  validation?: unknown
}

export interface SqlAgentRequestOptions {
  signal?: AbortSignal
  timeoutMs?: number
}

let activeCsrfToken = ''

export function setSqlAgentCsrfToken(token?: string) {
  activeCsrfToken = token || ''
}

export function getSqlAgentCsrfToken(): string {
  return activeCsrfToken
}

export function generateDraftUuid(): string {
  if (typeof crypto !== 'undefined') {
    if (typeof crypto.randomUUID === 'function') {
      return crypto.randomUUID()
    }
    if (typeof crypto.getRandomValues === 'function') {
      const bytes = new Uint8Array(16)
      crypto.getRandomValues(bytes)
      bytes[6] = (bytes[6] & 0x0f) | 0x40 // Version 4
      bytes[8] = (bytes[8] & 0x3f) | 0x80 // Variant RFC 4122
      const hex = Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('')
      return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
    }
  }
  throw new Error('Web Crypto API 不可用，无法生成符合 RFC 4122 的标准草稿 UUID')
}

export function isDraftEndpointId(id: string): boolean {
  return typeof id === 'string' && id.startsWith('draft:')
}

export function parseDraftId(id: string): string {
  return id.startsWith('draft:') ? id.slice('draft:'.length) : id
}

export function buildSqlAgentTaskBasePath(appId: string, endpointId: string): string {
  const encApp = encodeURIComponent(appId)
  if (isDraftEndpointId(endpointId)) {
    const draftId = parseDraftId(endpointId)
    return `${apiBase()}/api/apps/${encApp}/sql-agent/drafts/${encodeURIComponent(draftId)}/tasks`
  }
  return `${apiBase()}/api/apps/${encApp}/endpoints/${encodeURIComponent(endpointId)}/sql-agent/tasks`
}

export function extractGroovyScriptFromEnvelope(envelope?: { json: string } | null): string {
  if (!envelope || !envelope.json) return ''
  try {
    const parsed = JSON.parse(envelope.json)
    if (parsed && parsed.version === 'groovy-response.v1' && typeof parsed.script === 'string') {
      return parsed.script
    }
  } catch {
    // fallback
  }
  return ''
}

/** Extract strictly permitted draft fields per contract */
export function extractDraftSubset(form: EndpointInput, endpoint?: Endpoint | null): SqlAgentDraftSubset {
  return {
    mode: 'script',
    method: form.method,
    datasourceId: form.datasourceId,
    rowVersion: endpoint?.rowVersion ?? 0,
    sql: form.sql || '',
    params: (form.params || []).map(p => ({ ...p })),
    jsonExample: form.jsonExample || '',
    responseShape: form.responseShape ?? 'rows',
    responseTemplate: form.responseTemplate ?? '',
    responseEncoding: form.responseEncoding ?? 'legacy',
    responseScript: form.responseScript ?? ''
  }
}

function combineSignals(timeoutMs: number, callerSignal?: AbortSignal): { signal: AbortSignal; cleanup: () => void } {
  const controller = new AbortController()
  let timer: ReturnType<typeof setTimeout> | undefined = setTimeout(() => {
    controller.abort(new ApiError('等待响应超时，结果未确认。请稍后重试。', 0, null, { code: 'REQUEST_TIMEOUT' }))
  }, timeoutMs)

  let onCallerAbort: (() => void) | undefined
  if (callerSignal) {
    if (callerSignal.aborted) {
      clearTimeout(timer)
      controller.abort(callerSignal.reason)
    } else {
      onCallerAbort = () => {
        if (timer) clearTimeout(timer)
        controller.abort(callerSignal.reason)
      }
      callerSignal.addEventListener('abort', onCallerAbort, { once: true })
    }
  }

  const cleanup = () => {
    if (timer) {
      clearTimeout(timer)
      timer = undefined
    }
    if (callerSignal && onCallerAbort) {
      callerSignal.removeEventListener('abort', onCallerAbort)
    }
  }

  return { signal: controller.signal, cleanup }
}

async function fetchJsonText<T>(
  url: string,
  init: RequestInit,
  defaultTimeoutMs: number,
  options?: SqlAgentRequestOptions,
  defaultErrorMessage = '请求失败'
): Promise<T> {
  const timeoutMs = options?.timeoutMs ?? defaultTimeoutMs
  const { signal, cleanup } = combineSignals(timeoutMs, options?.signal)
  let res: Response
  let text = ''
  try {
    res = await fetch(url, { ...init, signal })
    if (res.status !== 204) {
      text = await res.text()
    }
  } catch (err: unknown) {
    cleanup()
    if (options?.signal?.aborted) {
      throw options.signal.reason || new Error('Aborted')
    }
    if (err instanceof ApiError) throw err
    const isTimeout = signal.aborted && !options?.signal?.aborted
    if (isTimeout) {
      throw new ApiError('等待响应超时，结果未确认。请稍后重试。', 0, null, { code: 'REQUEST_TIMEOUT' })
    }
    const msg = err instanceof Error ? err.message : String(err)
    throw new ApiError(msg || '网络请求失败', 0, null, { code: 'NETWORK_ERROR' })
  }
  cleanup()

  const headerReqId = res.headers.get('X-Request-Id') || res.headers.get('x-request-id')
  let data: unknown = null
  if (text) {
    try {
      data = JSON.parse(text)
    } catch {
      data = { message: text }
    }
  }

  if (res.status === 204) {
    return undefined as unknown as T
  }

  if (!res.ok) {
    const rawObj = data && typeof data === 'object' ? (data as Record<string, unknown>) : null
    const code = rawObj && typeof rawObj.code === 'string' ? rawObj.code : null
    const reqId = (rawObj && typeof rawObj.requestId === 'string' && rawObj.requestId) || (headerReqId && headerReqId.trim() ? headerReqId.trim() : null)
    const message = (rawObj && typeof rawObj.message === 'string' && rawObj.message)
      || (rawObj && typeof rawObj.reason === 'string' && rawObj.reason)
      || (typeof data === 'string' && data ? data : null)
      || `${defaultErrorMessage} (${res.status})`
    throw new ApiError(message, res.status, data, {
      code,
      requestId: reqId
    })
  }

  return data as T
}

export async function getSqlAgentStatus(options?: SqlAgentRequestOptions): Promise<SqlAgentStatus> {
  const data = await fetchJsonText<SqlAgentStatus>(
    `${apiBase()}/api/sql/agent/status`,
    { method: 'GET' },
    10_000,
    options,
    '获取 SQL Agent 状态失败'
  )
  if (data?.csrfToken) {
    activeCsrfToken = data.csrfToken
  }
  return data
}

export async function createSqlAgentTask(
  appId: string,
  endpointId: string,
  req: SqlAgentTaskCreateRequest,
  options?: SqlAgentRequestOptions
): Promise<SqlAgentTask> {
  const headers: Record<string, string> = {
    'Content-Type': 'application/json'
  }
  if (activeCsrfToken) {
    headers['X-SQL-Agent-CSRF'] = activeCsrfToken
  }
  return fetchJsonText<SqlAgentTask>(
    buildSqlAgentTaskBasePath(appId, endpointId),
    {
      method: 'POST',
      headers,
      body: JSON.stringify(req)
    },
    30_000,
    options,
    '创建 SQL Agent 任务失败'
  )
}

export async function getSqlAgentTask(
  appId: string,
  endpointId: string,
  taskId: string,
  options?: SqlAgentRequestOptions
): Promise<SqlAgentTask> {
  return fetchJsonText<SqlAgentTask>(
    `${buildSqlAgentTaskBasePath(appId, endpointId)}/${encodeURIComponent(taskId)}`,
    { method: 'GET' },
    10_000,
    options,
    '获取任务详情失败'
  )
}

export async function cancelSqlAgentTask(
  appId: string,
  endpointId: string,
  taskId: string,
  options?: SqlAgentRequestOptions
): Promise<void> {
  const headers: Record<string, string> = {}
  if (activeCsrfToken) {
    headers['X-SQL-Agent-CSRF'] = activeCsrfToken
  }
  await fetchJsonText<void>(
    `${buildSqlAgentTaskBasePath(appId, endpointId)}/${encodeURIComponent(taskId)}/cancel`,
    {
      method: 'POST',
      headers
    },
    10_000,
    options,
    '取消任务失败'
  )
}

export async function validateSqlAgentTask(
  appId: string,
  endpointId: string,
  taskId: string,
  body: SqlAgentValidateRequest,
  options?: SqlAgentRequestOptions
): Promise<SqlAgentValidateResult> {
  const headers: Record<string, string> = {
    'Content-Type': 'application/json'
  }
  if (activeCsrfToken) {
    headers['X-SQL-Agent-CSRF'] = activeCsrfToken
  }
  return fetchJsonText<SqlAgentValidateResult>(
    `${buildSqlAgentTaskBasePath(appId, endpointId)}/${encodeURIComponent(taskId)}/validate`,
    {
      method: 'POST',
      headers,
      body: JSON.stringify(body)
    },
    15_000,
    options,
    '验证任务提案失败'
  )
}
