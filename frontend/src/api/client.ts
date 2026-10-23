/**
 * 页面只通过这里访问数据。
 * 没配 VITE_API_BASE 时，浏览器请求同源的契约路径 /api/...
 * Vite 开发服务器把管理 API 和自定义完整请求路径转到 LINGYE_API_TARGET（后端没有 CORS）。
 * 不在浏览器里的调用直接打 18080。不再把应用、接口、数据源、测试、发布落到 localStorage。
 * 密码只放在请求体里，不写日志，也不从响应里回显。
 */
export type { PublishResult } from '../types'
import type {
  App,
  AppInput,
  AppUpdateInput,
  ConnectionProof,
  ConnectionTestRequest,
  ConnectionTestResult,
  Datasource,
  DatasourceInput,
  DatasourceUpdateInput,
  DatasourceReference,
  DeleteDatasourceResult,
  Endpoint,
  EndpointCall,
  EndpointCallsResult,
  EndpointInput,
  EndpointUpdateInput,
  EndpointSummary,
  EndpointTransport,
  InfraTransportInfo,
  PublishResult,
  RealScriptTest,
  RevisionSummary,
  RevisionDetail,
  RevisionTestRequest,
  RollbackEndpointInput,
  RollbackResult,
  ScriptTestRequest,
  ScriptTestResult,
  SqlAnalysis,
  CallLogsResult,
  ListCallLogsParams,
  TransportSchemeInfo,
} from '../types'
import type { PublishedContract } from '../publishedContract'
import { extractEndpointCalls, normalizeCallLogsResult, normalizeCallLogPersistence, normalizeEndpointCall, type NormalizedEndpointCall } from '../open/call'
import { validRevisionNumber } from '../revisionNumber'
import { endpointRouteErrors, validSuccessHttpStatus, validTransport } from '../endpointRoute'

function apiBase(): string {
  const configured = import.meta.env.VITE_API_BASE
  if (typeof configured === 'string' && configured.length > 0) return configured.replace(/\/$/, '')
  if (typeof window === 'undefined') return 'http://127.0.0.1:18080'
  return ''
}

const TEST_CONN_FIELDS = ['id', 'name', 'dbType', 'host', 'port', 'database', 'schema', 'username', 'password', 'options']
const TEST_CONN_RESPONSE = ['ok', 'reason']
const TEST_SCRIPT_FIELDS = [
  'method', 'datasourceId', 'sql', 'params', 'payload', 'timeoutSec', 'maxReturnRows', 'maxAffectedRows',
]
const TEST_SCRIPT_RESPONSE = [
  'committed', 'outcome', 'rolledBack', 'limitExceeded', 'statements', 'outputFields', 'message',
  'statements[].index', 'statements[].status', 'statements[].affectedRows', 'statements[].returnedFields',
]

export class ApiError extends Error {
  status: number
  data: unknown
  requestId: string | null
  field: string | null
  code: string | null
  blockReasons: { code: string; message: string }[]
  constructor(message: string, status: number, data: unknown, meta?: {
    requestId?: string | null
    field?: string | null
    code?: string | null
    blockReasons?: { code: string; message: string }[]
  }) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.data = data
    this.requestId = meta?.requestId ?? readRequestId(data)
    this.field = meta?.field ?? readField(data)
    this.code = meta?.code ?? readCode(data)
    this.blockReasons = meta?.blockReasons ?? readBlockReasons(data)
  }
}

function readRequestId(data: unknown): string | null {
  if (!data || typeof data !== 'object') return null
  const v = (data as { requestId?: unknown }).requestId
  return typeof v === 'string' && v.trim() ? v.trim() : null
}

function readField(data: unknown): string | null {
  if (!data || typeof data !== 'object') return null
  const v = (data as { field?: unknown }).field
  return typeof v === 'string' && v.trim() ? v.trim() : null
}

function readCode(data: unknown): string | null {
  if (!data || typeof data !== 'object') return null
  const v = (data as { code?: unknown }).code
  return typeof v === 'string' && v.trim() ? v.trim() : null
}

function readBlockReasons(data: unknown): { code: string; message: string }[] {
  if (!data || typeof data !== 'object') return []
  const raw = (data as { blockReasons?: unknown }).blockReasons
  if (!Array.isArray(raw)) return []
  const out: { code: string; message: string }[] = []
  for (const item of raw) {
    if (!item || typeof item !== 'object') continue
    const row = item as { code?: unknown; message?: unknown }
    const code = typeof row.code === 'string' ? row.code : ''
    const message = typeof row.message === 'string' ? row.message : ''
    if (code || message) out.push({ code, message })
  }
  return out
}

/** 从 409 VERSION_CONFLICT 体读出服务端当前 rowVersion。 */
export function readServerRowVersion(data: unknown): number | null {
  if (!data || typeof data !== 'object') return null
  const v = (data as { rowVersion?: unknown }).rowVersion
  return typeof v === 'number' && Number.isFinite(v) ? v : null
}

/** 从错误或响应体抽出可展示的 requestId（可复制）。 */
export function apiRequestId(error: unknown): string | null {
  if (error instanceof ApiError) return error.requestId
  return readRequestId(error)
}

export function apiField(error: unknown): string | null {
  if (error instanceof ApiError) return error.field
  return readField(error)
}

function unreachableConnection(): ConnectionTestResult {
  return {
    unreachable: true,
    ok: false,
    reason: '测试连接没有连上后端，没有当成成功。已填的内容都还在。',
    request: { method: 'POST', path: '/api/datasources/test-connection', bodyFields: TEST_CONN_FIELDS },
    responseFields: TEST_CONN_RESPONSE,
  }
}

function unreachableScript(path: string, reason?: string): Extract<ScriptTestResult, { unreachable: true }> {
  return {
    unreachable: true,
    reason: reason || '测试请求未收到完整响应，结果未确认，也没有当成测过。不会自动再请求一次。',
    request: { method: 'POST', path, bodyFields: TEST_SCRIPT_FIELDS },
    responseFields: TEST_SCRIPT_RESPONSE,
  }
}

function isNetworkError(error: unknown): boolean {
  if (error instanceof ApiError) return false
  if (error instanceof TypeError) return true
  const message = error instanceof Error ? error.message : ''
  return message.includes('Failed to fetch') || message.includes('fetch failed') || message.includes('ECONNREFUSED')
}

function reasonOf(data: unknown, status: number): string {
  if (data && typeof data === 'object') {
    const record = data as { reason?: unknown; message?: unknown }
    if (typeof record.reason === 'string' && record.reason.trim()) return record.reason
    if (typeof record.message === 'string' && record.message.trim()) return record.message
  }
  return `请求失败（${status}）`
}

const MANAGEMENT_WAIT_MS = 30_000
const EXECUTION_RESPONSE_GRACE_MS = 15_000

/** A historical/published configuration may be unavailable; allow the server's maximum budget then. */
function executionWaitMs(timeoutSec?: number): number {
  const seconds = typeof timeoutSec === 'number' && Number.isFinite(timeoutSec) && timeoutSec >= 1
    ? Math.min(timeoutSec, 3600) : 3600
  return seconds * 1000 + EXECUTION_RESPONSE_GRACE_MS
}

/** Keep the abort active until the entire body has arrived, and always release its timer. */
async function fetchText(path: string, init: RequestInit, timeoutMs: number): Promise<{ res: Response; text: string }> {
  const controller = new AbortController()
  let timedOut = false
  let requestId: string | null = null
  const timer = setTimeout(() => { timedOut = true; controller.abort() }, timeoutMs)
  try {
    const res = await fetch(`${apiBase()}${path}`, { ...init, signal: controller.signal })
    requestId = res.headers.get('X-Request-Id')
    const text = res.status === 204 ? '' : await res.text()
    return { res, text }
  } catch (error) {
    if (timedOut) {
      throw new ApiError('等待响应超时，结果未确认。请先核对调用记录，避免重复提交；本次不会自动重试。', 0, null, { code: 'REQUEST_TIMEOUT', requestId })
    }
    if (isNetworkError(error)) throw new TypeError(error instanceof Error ? error.message : 'Failed to fetch')
    throw error
  } finally {
    clearTimeout(timer)
  }
}

/** 只发一次。204 空响应不当成失败。不打印请求体，避免密码进日志。 */
async function request<T>(method: string, path: string, body?: unknown, timeoutMs = MANAGEMENT_WAIT_MS): Promise<T> {
  const headers: Record<string, string> = {}
  let payload: string | undefined
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json'
    payload = JSON.stringify(body)
  }
  const { res, text } = await fetchText(path, { method, headers, body: payload }, timeoutMs)
  const headerRequestId = res.headers.get('X-Request-Id') || res.headers.get('x-request-id')
  if (res.status === 204) return undefined as T
  let data: unknown
  if (text) {
    try {
      data = JSON.parse(text) as unknown
    } catch {
      data = { message: text }
    }
  }
  if (!res.ok) {
    const bodyId = readRequestId(data)
    throw new ApiError(reasonOf(data, res.status), res.status, data, {
      requestId: bodyId || (headerRequestId && headerRequestId.trim() ? headerRequestId.trim() : null),
    })
  }
  return data as T
}

export function asScriptTest(data: unknown): RealScriptTest | null {
  if (!data || typeof data !== 'object') return null
  const row = data as {
    committed?: unknown
    outcome?: unknown
    rolledBack?: unknown
    transactionStatus?: unknown
    limitExceeded?: unknown
    statements?: unknown
    outputFields?: unknown
    message?: unknown
    revisionId?: unknown
    revisionNumber?: unknown
    testedRevisionNumber?: unknown
    testedAt?: unknown
    requestId?: unknown
    result?: RealScriptTest['result']
    responsePreview?: RealScriptTest['responsePreview']
    field?: unknown
    workflowSteps?: RealScriptTest['workflowSteps']
    failedStep?: string
    data?: unknown
    code?: unknown
    durationMs?: unknown
    source?: unknown
    draft?: unknown
    externalCallsPossible?: unknown
  }
  if (row.outcome !== 'passed' && row.outcome !== 'failed' && row.outcome !== 'unknown') return null
  if (typeof row.committed !== 'boolean') return null
  if (!Array.isArray(row.statements) || !Array.isArray(row.outputFields)) return null
  const limit = row.limitExceeded
  if (limit !== null && limit !== 'timeout' && limit !== 'maxReturnRows' && limit !== 'maxAffectedRows') return null
  const tx = row.transactionStatus
  const transactionStatus =
    tx === 'not_started' || tx === 'committed' || tx === 'rolled_back' || tx === 'unknown' || tx === 'not_applicable' ? tx : undefined
  const parsed: RealScriptTest = {
    unreachable: false,
    committed: row.committed,
    outcome: row.outcome,
    rolledBack: Boolean(row.rolledBack),
    transactionStatus,
    limitExceeded: limit,
    statements: row.statements as RealScriptTest['statements'],
    outputFields: row.outputFields.filter((item): item is string => typeof item === 'string'),
    externalCallsPossible: typeof row.externalCallsPossible === 'boolean' ? row.externalCallsPossible : undefined,
    message: typeof row.message === 'string' ? row.message : undefined,
    revisionId: typeof row.revisionId === 'string' ? row.revisionId : undefined,
    revisionNumber: validRevisionNumber(row.revisionNumber) ?? undefined,
    testedRevisionNumber: validRevisionNumber(row.testedRevisionNumber) ?? undefined,
    testedAt: typeof row.testedAt === 'string' ? row.testedAt : undefined,
    requestId: typeof row.requestId === 'string' ? row.requestId : undefined,
    raw: data,
    field: typeof row.field === 'string' ? row.field : undefined,
    workflowSteps: row.workflowSteps,
    failedStep: row.failedStep,
    result: row.result,
    responsePreview: row.responsePreview,
  }
  // 有 data 字段才带上（含 null）；不伪造行数据
  if (Object.prototype.hasOwnProperty.call(row, 'data')) {
    parsed.data = row.data
  }
  if (typeof row.code === 'string' || typeof row.code === 'number') {
    parsed.code = row.code
  }
  if (typeof row.durationMs === 'number' && Number.isFinite(row.durationMs)) {
    parsed.durationMs = row.durationMs
  }
  if (typeof row.source === 'string') {
    parsed.source = row.source
  }
  if (typeof row.draft === 'boolean') {
    parsed.draft = row.draft
  }
  return parsed
}

export function normalizeEndpoint<T extends Partial<Endpoint>>(data: T): T {
  if (!data || typeof data !== 'object') return data
  if ('revisionNumber' in data) {
    data.revisionNumber = validRevisionNumber(data.revisionNumber)
  }
  if ('testedRevisionNumber' in data) {
    data.testedRevisionNumber = validRevisionNumber(data.testedRevisionNumber)
  }
  if ('publishedRevisionNumber' in data) {
    data.publishedRevisionNumber = validRevisionNumber(data.publishedRevisionNumber)
  }
  if (data.pathMode === undefined) {
    data.pathMode = 'prefixed'
  }
  if (data.successHttpStatus === undefined) {
    data.successHttpStatus = 200
  }
  if (data.transport === undefined || data.transport === null) {
    data.transport = 'https'
  } else {
    data.transport = validTransport(data.transport)
  }
  if (Array.isArray(data.callUrls)) {
    data.callUrls = data.callUrls.filter((x): x is string => typeof x === 'string')
  }
  if (data.publishedContract && typeof data.publishedContract === 'object') {
    data.publishedContract.revisionNumber = validRevisionNumber(data.publishedContract.revisionNumber)
    if (data.publishedContract.pathMode === undefined) {
      data.publishedContract.pathMode = 'prefixed'
    }
    if (data.publishedContract.successHttpStatus === undefined) {
      data.publishedContract.successHttpStatus = 200
    }
    if (data.publishedContract.transport === undefined || data.publishedContract.transport === null) {
      data.publishedContract.transport = 'https'
    } else {
      data.publishedContract.transport = validTransport(data.publishedContract.transport)
    }
  }
  return data
}

export function normalizeEndpointSummary(data: unknown): EndpointSummary | null {
  if (!data || typeof data !== 'object') return null
  const row = data as Record<string, unknown>
  return {
    ...(row as unknown as EndpointSummary),
    revisionNumber: validRevisionNumber(row.revisionNumber),
    testedRevisionNumber: validRevisionNumber(row.testedRevisionNumber),
    publishedRevisionNumber: validRevisionNumber(row.publishedRevisionNumber),
    pathMode: row.pathMode === 'custom' ? 'custom' : 'prefixed',
    successHttpStatus: validSuccessHttpStatus(row.successHttpStatus) ? (row.successHttpStatus as number) : 200,
    transport: validTransport(row.transport),
    requestPath: typeof row.requestPath === 'string' ? row.requestPath : undefined,
  }
}

export function normalizeRevisionSummary(data: unknown): RevisionSummary | null {
  if (!data || typeof data !== 'object') return null
  const r = data as Record<string, unknown>
  if (typeof r.revisionId !== 'string') return null
  return {
    revisionId: r.revisionId,
    revisionNumber: validRevisionNumber(r.revisionNumber) ?? undefined,
    stamp: typeof r.stamp === 'string' ? r.stamp : null,
    method: typeof r.method === 'string' ? r.method : null,
    path: typeof r.path === 'string' ? r.path : null,
    pathMode: r.pathMode === 'custom' ? 'custom' : 'prefixed',
    successHttpStatus: validSuccessHttpStatus(r.successHttpStatus) ? (r.successHttpStatus as number) : 200,
    transport: validTransport(r.transport),
    requestPath: typeof r.requestPath === 'string' ? r.requestPath : undefined,
    sqlPreview: typeof r.sqlPreview === 'string' ? r.sqlPreview : null,
    published: Boolean(r.published),
    currentDraft: Boolean(r.currentDraft),
    createdAt: typeof r.createdAt === 'string' ? r.createdAt : (typeof r.stamp === 'string' ? r.stamp : null),
    publishedAt: typeof r.publishedAt === 'string' ? r.publishedAt : null,
  }
}

export function validRowVersion(v: unknown): number | undefined {
  return typeof v === 'number' && Number.isSafeInteger(v) && v >= 1 ? v : undefined
}

function requireRowVersion(rowVersion: unknown): number {
  const valid = validRowVersion(rowVersion)
  if (valid === undefined) {
    throw new ApiError('缺少有效版本信息，请重新加载最新配置后再保存', 400, {
      code: 'VALIDATION_ERROR',
      field: 'rowVersion',
      message: '缺少有效版本信息，请重新加载最新配置后再保存',
    })
  }
  return valid
}

function normalizeRowVersionItem<T extends { rowVersion?: unknown }>(item: T): T {
  if (!item || typeof item !== 'object') return item
  if ('rowVersion' in item) {
    const rv = validRowVersion(item.rowVersion)
    if (rv !== undefined) {
      item.rowVersion = rv
    } else {
      delete item.rowVersion
    }
  }
  return item
}

export async function listApps(): Promise<App[]> {
  const data = await request<App[]>('GET', '/api/apps')
  return Array.isArray(data) ? data.map(normalizeRowVersionItem) : []
}

export async function createApp(body: AppInput): Promise<App> {
  const data = await request<App>('POST', '/api/apps', body)
  return normalizeRowVersionItem(data)
}

export async function getApp(id: string): Promise<App> {
  const data = await request<App>('GET', `/api/apps/${id}`)
  return normalizeRowVersionItem(data)
}

export async function updateApp(id: string, body: AppUpdateInput): Promise<App> {
  const rowVersion = requireRowVersion(body?.rowVersion)
  const data = await request<App>('PUT', `/api/apps/${id}`, { ...body, rowVersion })
  return normalizeRowVersionItem(data)
}

export function deleteApp(id: string): Promise<void> {
  return request('DELETE', `/api/apps/${id}`)
}

export async function listEndpoints(appId: string): Promise<EndpointSummary[]> {
  const data = await request<unknown[]>('GET', `/api/apps/${appId}/endpoints`)
  if (!Array.isArray(data)) return []
  return data.map(normalizeEndpointSummary).filter((x): x is EndpointSummary => x !== null)
}

export async function getEndpoint(appId: string, endpointId: string): Promise<Endpoint> {
  const data = await request<Endpoint>('GET', `/api/apps/${appId}/endpoints/${endpointId}`)
  return normalizeEndpoint(data)
}

export async function createEndpoint(appId: string, body: EndpointInput): Promise<Endpoint> {
  validateRouteInput(body)
  const data = await request<Endpoint>('POST', `/api/apps/${appId}/endpoints`, body)
  return normalizeEndpoint(data)
}

export async function updateEndpoint(appId: string, endpointId: string, body: EndpointUpdateInput): Promise<Endpoint> {
  const rowVersion = requireRowVersion(body?.rowVersion)
  validateRouteInput(body)
  const data = await request<Endpoint>('PUT', `/api/apps/${appId}/endpoints/${endpointId}`, { ...body, rowVersion })
  return normalizeEndpoint(data)
}

export function deleteEndpoint(appId: string, endpointId: string): Promise<void> {
  return request('DELETE', `/api/apps/${appId}/endpoints/${endpointId}`)
}

/** 修订历史（含已归档快照与当前草稿）。 */
export async function listRevisions(appId: string, endpointId: string): Promise<RevisionSummary[]> {
  const data = await request<unknown[]>('GET', `/api/apps/${appId}/endpoints/${endpointId}/revisions`)
  if (!Array.isArray(data)) return []
  return data.map(normalizeRevisionSummary).filter((x): x is RevisionSummary => x !== null)
}

export function normalizeRevisionDetail(data: unknown): RevisionDetail {
  if (!data || typeof data !== 'object') {
    throw new ApiError('版本详情格式无效', 500, data)
  }
  const r = data as Record<string, unknown>
  const method = r.method === 'GET' ? 'GET' : 'POST'
  return {
    revisionId: String(r.revisionId || ''),
    revisionNumber: validRevisionNumber(r.revisionNumber),
    published: Boolean(r.published),
    currentDraft: Boolean(r.currentDraft),
    mode: r.mode === 'workflow' ? 'workflow' : 'script',
    method,
    path: typeof r.path === 'string' ? r.path : '',
    pathMode: r.pathMode === 'custom' ? 'custom' : 'prefixed',
    successHttpStatus: validSuccessHttpStatus(r.successHttpStatus) ? (r.successHttpStatus as number) : 200,
    transport: validTransport(r.transport),
    requestPath: typeof r.requestPath === 'string' ? r.requestPath : undefined,
    contentType: typeof r.contentType === 'string' ? r.contentType : 'application/json',
    datasourceId: typeof r.datasourceId === 'string' ? r.datasourceId : null,
    datasourceName: typeof r.datasourceName === 'string' ? r.datasourceName : '',
    timeoutSec: typeof r.timeoutSec === 'number' && Number.isInteger(r.timeoutSec) && r.timeoutSec >= 1 && r.timeoutSec <= 3600 ? r.timeoutSec : undefined,
    jsonExample: typeof r.jsonExample === 'string' ? r.jsonExample : '',
    params: Array.isArray(r.params) ? (r.params as import('../types').ParamRow[]) : [],
    responseEncoding: r.responseEncoding === 'structured' ? 'structured' : 'legacy',
    responseShape: r.responseShape === 'array' || r.responseShape === 'object' ? r.responseShape : 'rows',
    responseTemplate: typeof r.responseTemplate === 'string' ? r.responseTemplate : '',
    responseScript: typeof r.responseScript === 'string' ? r.responseScript : '',
    successCode: typeof r.successCode === 'string' ? r.successCode : '0000',
    successMessage: typeof r.successMessage === 'string' ? r.successMessage : '成功',
    failureCode: typeof r.failureCode === 'string' ? r.failureCode : '9999',
    failureMessage: typeof r.failureMessage === 'string' ? r.failureMessage : '失败',
    createdAt: typeof r.createdAt === 'string' ? r.createdAt : null,
    publishedAt: typeof r.publishedAt === 'string' ? r.publishedAt : null,
  }
}

/**
 * 只读取保存历史或当前 publishedSnapshot 详情。
 * 尚无快照的当前草稿或不存在的修订返回 404（错误信息转为“版本试运行接口暂不可用”）。
 */
export async function getRevision(
  appId: string,
  endpointId: string,
  revisionId: string,
): Promise<RevisionDetail> {
  const path = `/api/apps/${appId}/endpoints/${endpointId}/revisions/${revisionId}`
  try {
    const data = await request<unknown>('GET', path)
    return normalizeRevisionDetail(data)
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) {
      throw new ApiError('版本试运行接口暂不可用', 404, error.data, {
        requestId: error.requestId,
        code: error.code,
      })
    }
    throw error
  }
}

/**
 * 版本内部试运行：只执行快照并自动回滚，不写入业务数据、不计入调用日志。
 * 404 时明确报错“版本试运行接口暂不可用”，绝不 fallback 至 invokeOpen / testEndpoint / rollback。
 */
export async function testRevision(
  appId: string,
  endpointId: string,
  revisionId: string,
  body?: RevisionTestRequest,
  timeoutSec?: number,
): Promise<ScriptTestResult> {
  const path = `/api/apps/${appId}/endpoints/${endpointId}/revisions/${revisionId}/test`
  const requestBody: Record<string, unknown> = {
    payload: body?.payload !== undefined && body.payload !== null && typeof body.payload === 'object' && !Array.isArray(body.payload) ? body.payload : (body?.payload ?? {}),
    headers: body?.headers && typeof body.headers === 'object' && !Array.isArray(body.headers) ? body.headers : {},
    query: body?.query && typeof body.query === 'object' && !Array.isArray(body.query) ? body.query : {},
  }
  if (typeof body?.allowExternalCalls === 'boolean') {
    requestBody.allowExternalCalls = body.allowExternalCalls
  }
  try {
    const data = await request<unknown>('POST', path, requestBody, executionWaitMs(timeoutSec))
    const parsed = asScriptTest(data)
    if (!parsed) {
      return unreachableScript(path, '后端没有返回可识别的测试结果，没有当成成功，也没有在本地补一条。')
    }
    return parsed
  } catch (error) {
    if (isNetworkError(error)) return unreachableScript(path)
    if (error instanceof ApiError) {
      if (error.status === 404) {
        throw new ApiError('版本试运行接口暂不可用', 404, error.data, {
          requestId: error.requestId,
          code: error.code,
        })
      }
      const parsed = asScriptTest(error.data)
      if (parsed) return parsed
      throw error
    }
    throw error
  }
}

/**
 * 回退到历史 revisionId：服务端复制为新草稿（untested），线上 publishedSnapshot 不变。
 * 成功后需再测再发。
 */
export async function rollbackEndpoint(
  appId: string,
  endpointId: string,
  body: RollbackEndpointInput,
): Promise<RollbackResult> {
  const rowVersion = requireRowVersion(body?.rowVersion)
  const data = await request<RollbackResult>('POST', `/api/apps/${appId}/endpoints/${endpointId}/rollback`, {
    revisionId: body.revisionId,
    rowVersion,
  })
  if (data && 'rolledBackFromRevisionNumber' in data) {
    data.rolledBackFromRevisionNumber = validRevisionNumber((data as any).rolledBackFromRevisionNumber)
  }
  return normalizeEndpoint(data)
}

/** 将历史不可变快照直接作为新线上修订发布，并由后端在提交后刷新 Redis 缓存。 */
export async function rollbackAndPublishEndpoint(
  appId: string,
  endpointId: string,
  body: RollbackEndpointInput,
): Promise<RollbackResult> {
  const rowVersion = requireRowVersion(body?.rowVersion)
  const data = await request<RollbackResult>('POST', `/api/apps/${appId}/endpoints/${endpointId}/rollback-publish`, {
    revisionId: body.revisionId,
    rowVersion,
  })
  if (data && 'rolledBackFromRevisionNumber' in data) {
    data.rolledBackFromRevisionNumber = validRevisionNumber((data as any).rolledBackFromRevisionNumber)
  }
  if (data && 'cacheRevisionNumber' in data) {
    data.cacheRevisionNumber = validRevisionNumber((data as any).cacheRevisionNumber)
  }
  return normalizeEndpoint(data) as RollbackResult
}

export async function listDatasources(): Promise<Datasource[]> {
  const data = await request<Datasource[]>('GET', '/api/datasources')
  return Array.isArray(data) ? data.map(normalizeRowVersionItem) : []
}

export async function getDatasource(id: string): Promise<Datasource> {
  const data = await request<Datasource>('GET', `/api/datasources/${id}`)
  return normalizeRowVersionItem(data)
}

export async function createDatasource(body: DatasourceInput, _proof?: ConnectionProof): Promise<Datasource> {
  const data = await request<Datasource>('POST', '/api/datasources', body)
  return normalizeRowVersionItem(data)
}

export async function updateDatasource(id: string, body: DatasourceUpdateInput, _proof?: ConnectionProof): Promise<Datasource> {
  const rowVersion = requireRowVersion(body?.rowVersion)
  const data = await request<Datasource>('PUT', `/api/datasources/${id}`, { ...body, rowVersion })
  return normalizeRowVersionItem(data)
}

export async function invalidateDatasource(id: string): Promise<Datasource> {
  const data = await request<Datasource>('POST', `/api/datasources/${id}/invalidate`)
  return normalizeRowVersionItem(data)
}

export function listDatasourceReferences(id: string): Promise<DatasourceReference[]> {
  return request('GET', `/api/datasources/${id}/references`)
}

export function deleteDatasource(id: string, opts?: { force?: boolean }): Promise<DeleteDatasourceResult> {
  const path = `/api/datasources/${id}${opts?.force ? '?force=true' : ''}`
  return request<DeleteDatasourceResult>('DELETE', path).catch((error: unknown) => {
    if (error instanceof ApiError && error.status === 409 && error.data && typeof error.data === 'object' && 'references' in error.data) {
      return { deleted: false, references: (error.data as DeleteDatasourceResult).references }
    }
    throw error
  })
}

/** 失败时用后端的 reason / message，不把失败改成成功，也不在本地补一条连接结果。 */
export async function testConnection(body: ConnectionTestRequest): Promise<ConnectionTestResult> {
  try {
    const data = await request<{ ok?: boolean; reason?: string }>('POST', '/api/datasources/test-connection', body)
    if (data && data.ok === true) return { unreachable: false, ok: true, proof: { token: 'backend' } }
    const reason = data && typeof data.reason === 'string' && data.reason.trim() ? data.reason : '连接失败'
    return { unreachable: false, ok: false, reason }
  } catch (error) {
    if (isNetworkError(error)) return unreachableConnection()
    if (error instanceof ApiError) return { unreachable: false, ok: false, reason: error.message }
    const message = error instanceof Error ? error.message : '连接失败'
    return { unreachable: false, ok: false, reason: message }
  }
}

/**
 * 只请求一次。结果未知由后端的 outcome / status 表达，这里不会因为未知再发一次。
 * 失败只展示后端原因，不在本地造一条测试结果。
 */
export async function testScript(appId: string, endpointId: string, body: ScriptTestRequest): Promise<ScriptTestResult> {
  validateRouteInput(body)
  const path = `/api/apps/${appId}/endpoints/${endpointId}/test`
  try {
    const data = await request<unknown>('POST', path, body, executionWaitMs(body.timeoutSec))
    const parsed = asScriptTest(data)
    if (!parsed) {
      return unreachableScript(path, '后端没有返回可识别的测试结果，没有当成成功，也没有在本地补一条。')
    }
    return parsed
  } catch (error) {
    if (isNetworkError(error)) return unreachableScript(path)
    if (error instanceof ApiError) {
      const parsed = asScriptTest(error.data)
      if (parsed) return parsed
      return unreachableScript(path, error.message)
    }
    const message = error instanceof Error ? error.message : ''
    return unreachableScript(path, message || undefined)
  }
}

function validateRouteInput(body: { pathMode?: unknown; path?: string; successHttpStatus?: unknown }): void {
  const errors = endpointRouteErrors(body)
  if (errors.length) throw new ApiError(errors.join('；'), 400, { code: 'VALIDATION_ERROR' })
}

/** 测试结果以服务端保存的为准，不再往 localStorage 写一份。 */
export async function rememberTestResult(appId: string, endpointId: string, _result: RealScriptTest): Promise<Endpoint> {
  return getEndpoint(appId, endpointId)
}

export async function publishEndpoint(appId: string, endpointId: string, expectedRevisionId: string): Promise<PublishResult> {
  try {
    const data = await request<PublishResult>('POST', `/api/apps/${appId}/endpoints/${endpointId}/publish`, {
      expectedRevisionId,
    })
    return normalizePublishResult(data)
  } catch (error) {
    if (error instanceof ApiError) {
      const fromBody = normalizePublishResult(error.data)
      const reasons = fromBody.blockReasons ?? []
      if (fromBody.blocked || reasons.length || error.code === 'PUBLISH_BLOCKED' || error.code === 'PUBLISH_REVISION_CONFLICT' || error.status === 409) {
        return {
          ...fromBody,
          ok: false,
          blocked: true,
          code: fromBody.code || error.code || (error.status === 409 ? 'PUBLISH_REVISION_CONFLICT' : undefined),
          message: fromBody.message || error.message,
          requestId: fromBody.requestId || error.requestId || undefined,
          blockReasons: reasons.length ? reasons : (error.blockReasons.length ? error.blockReasons : (fromBody.code || error.code ? [{ code: fromBody.code || error.code || '', message: fromBody.message || error.message }] : [])),
        }
      }
    }
    throw error
  }
}

export function normalizePublishResult(data: unknown): PublishResult {
  if (!data || typeof data !== 'object') {
    return { ok: false, blocked: false, message: '发布响应无法识别', blockReasons: [] }
  }
  const row = data as Record<string, unknown>
  const blockReasons = readBlockReasons(data)
  const code = typeof row.code === 'string' ? row.code : (readCode(data) || undefined)
  const field = typeof row.field === 'string' ? row.field : (readField(data) || undefined)
  const expectedRevisionId = typeof row.expectedRevisionId === 'string' ? row.expectedRevisionId : undefined
  const currentRevisionId = typeof row.currentRevisionId === 'string' ? row.currentRevisionId : undefined
  const publishedAt = typeof row.publishedAt === 'string' ? row.publishedAt : undefined
  const revisionNumber = validRevisionNumber(row.revisionNumber) ?? undefined
  const publishedRevisionNumber = validRevisionNumber(row.publishedRevisionNumber) ?? undefined
  const pathMode = typeof row.pathMode === 'string' ? (row.pathMode === 'custom' ? 'custom' : 'prefixed') : undefined
  const successHttpStatus = validSuccessHttpStatus(row.successHttpStatus) ? (row.successHttpStatus as number) : undefined
  const requestPath = typeof row.requestPath === 'string' ? row.requestPath : undefined
  let publishedContract: PublishedContract | undefined = undefined
  if (row.publishedContract && typeof row.publishedContract === 'object') {
    const rawContract = row.publishedContract as Record<string, unknown>
    publishedContract = {
      ...(rawContract as unknown as PublishedContract),
      revisionNumber: validRevisionNumber(rawContract.revisionNumber) ?? publishedRevisionNumber ?? undefined,
      pathMode: rawContract.pathMode === 'custom' || rawContract.pathMode === 'prefixed' ? rawContract.pathMode : (pathMode ?? 'prefixed'),
      successHttpStatus: validSuccessHttpStatus(rawContract.successHttpStatus)
        ? (rawContract.successHttpStatus as number)
        : (successHttpStatus ?? 200),
      transport: validTransport(rawContract.transport),
      requestPath: typeof rawContract.requestPath === 'string' ? rawContract.requestPath : requestPath,
    }
  }

  return {
    ok: row.ok === true,
    blocked: row.blocked === true || blockReasons.length > 0 || code === 'PUBLISH_REVISION_CONFLICT',
    message: typeof row.message === 'string' ? row.message : '',
    code,
    field,
    expectedRevisionId,
    currentRevisionId,
    callUrl: typeof row.callUrl === 'string' ? row.callUrl : undefined,
    callUrls: Array.isArray(row.callUrls)
      ? row.callUrls.filter((x: unknown): x is string => typeof x === 'string')
      : undefined,
    transport: validTransport(row.transport),
    method: typeof row.method === 'string' ? row.method : undefined,
    path: typeof row.path === 'string' ? row.path : undefined,
    pathMode,
    successHttpStatus,
    requestPath,
    revisionId: typeof row.revisionId === 'string' ? row.revisionId : undefined,
    revisionNumber,
    publishedRevisionId: typeof row.publishedRevisionId === 'string' ? row.publishedRevisionId : undefined,
    publishedRevisionNumber,
    publishedAt,
    publishedContract,
    releaseId: typeof row.releaseId === 'string' ? row.releaseId : undefined,
    requestId: readRequestId(data) || undefined,
    blockReasons,
  }
}

export interface OpenInvokeResult {
  ok: boolean
  status: number
  /** 响应正文原文字符串。连不上或没有正文时为空，不另造 JSON。 */
  text: string
  data: unknown
  requestId?: string | null
}

export type OpenInvokeOptions = {
  headers?: Record<string,string>
  query?: Record<string,unknown>
  /** 接口配置的 method；缺省 POST（兼容旧调用方只传 path+body）。 */
  method?: string
  /** Immutable published execution budget; excludes the response/cleanup grace period. */
  timeoutSec?: number
}

/**
 * 正式试调用。按 method 发请求：GET 参数进 query，不写死 POST。
 * 第二参始终是业务 payload（GET→query，其它→JSON body）。
 * 成功和失败都带回响应正文，页面原样显示，不在本地造 rows，也不改外形。
 */
export async function invokeOpen(path: string, payload: unknown = {}, opts?: OpenInvokeOptions): Promise<OpenInvokeResult> {
  const method = (opts?.method && opts.method.trim() ? opts.method.trim() : 'POST').toUpperCase()
  const additionalQuery=opts?.query?payloadToQuery(opts.query):''
  const targetPath=additionalQuery?path+(path.includes('?')?'&':'?')+additionalQuery:path
  const built = buildOpenFetch(targetPath, method, payload)
  built.init.headers={...opts?.headers,...built.init.headers}
  let res: Response
  let text: string
  try {
    ;({ res, text } = await fetchText(built.url, built.init, executionWaitMs(opts?.timeoutSec)))
  } catch (error) {
    if (isNetworkError(error)) return { ok: false, status: 0, text: '', data: null, requestId: null }
    throw error
  }
  const headerRequestId = res.headers.get('X-Request-Id') || res.headers.get('x-request-id')
  let data: unknown = null
  if (text) {
    try {
      data = JSON.parse(text) as unknown
    } catch {
      data = text
    }
  }
  const requestId = readRequestId(data) || (headerRequestId && headerRequestId.trim() ? headerRequestId.trim() : null)
  return { ok: res.ok, status: res.status, text, data, requestId }
}

/** 按 method 组装 fetch：GET→query，带 body 的方法→JSON。 */
export function buildOpenFetch(path: string, method: string, payload: unknown): { url: string; init: RequestInit } {
  const verb = (method || 'POST').toUpperCase()
  const headers: Record<string, string> = {}
  if (verb === 'GET' || verb === 'HEAD') {
    const qs = payloadToQuery(payload)
    const url = qs ? (path.includes('?') ? `${path}&${qs}` : `${path}?${qs}`) : path
    return { url, init: { method: verb, headers } }
  }
  headers['Content-Type'] = 'application/json'
  return {
    url: path,
    init: {
      method: verb,
      headers,
      body: JSON.stringify(payload === undefined ? {} : payload),
    },
  }
}

function payloadToQuery(payload: unknown): string {
  if (payload === null || payload === undefined) return ''
  if (typeof payload !== 'object' || Array.isArray(payload)) return ''
  const q = new URLSearchParams()
  for (const [key, value] of Object.entries(payload as Record<string, unknown>)) {
    if (value === undefined || value === null) continue
    if (typeof value === 'object') {
      q.set(key, JSON.stringify(value))
      continue
    }
    q.set(key, String(value))
  }
  return q.toString()
}

/**
 * 正式调用记录（倒序）。404/501/连不上时返回空列表 + unavailableReason，不造假数据。
 * GET /api/apps/{appId}/endpoints/{id}/calls?limit=&offset=
 */
export async function listEndpointCalls(
  appId: string,
  endpointId: string,
  opts?: { limit?: number; offset?: number },
): Promise<EndpointCallsResult> {
  const limit = opts?.limit ?? 50
  const offset = opts?.offset ?? 0
  const path = `/api/apps/${appId}/endpoints/${endpointId}/calls?limit=${limit}&offset=${offset}`
  try {
    const data = await request<unknown>('GET', path)
    const persistence = normalizeCallLogPersistence(data && typeof data === 'object' ? (data as Record<string, unknown>).persistence : undefined)
    return { calls: extractEndpointCalls(data) as EndpointCall[], ...(persistence ? { persistence } : {}) }
  } catch (error) {
    if (isNetworkError(error)) {
      return { calls: [], unavailableReason: '连不上后端，暂无调用记录。' }
    }
    if (error instanceof ApiError) {
      if (error.status === 404 || error.status === 501) {
        return { calls: [], unavailableReason: error.message || '暂无调用记录' }
      }
      return { calls: [], unavailableReason: error.message || `请求失败（${error.status}）` }
    }
    const message = error instanceof Error ? error.message : ''
    return { calls: [], unavailableReason: message || '暂无调用记录' }
  }
}

/**
 * 管理全局调用日志查询（倒序分页）。
 * GET /api/admin/call-logs?appId=&endpointId=&outcome=&limit=50&offset=0
 * 不吞异常返回空态，便于页面区分加载/错误/空态。
 */
export async function listCallLogs(params?: ListCallLogsParams): Promise<CallLogsResult> {
  const query = new URLSearchParams()
  if (params?.appId?.trim()) query.set('appId', params.appId.trim())
  if (params?.endpointId?.trim()) query.set('endpointId', params.endpointId.trim())
  if (params?.outcome?.trim() && params.outcome.trim() !== 'all') query.set('outcome', params.outcome.trim())
  if (params?.appKeyword?.trim()) query.set('appKeyword', params.appKeyword.trim())
  if (params?.endpointKeyword?.trim()) query.set('endpointKeyword', params.endpointKeyword.trim())
  if (params?.payloadKeyword?.trim()) query.set('payloadKeyword', params.payloadKeyword.trim())
  if (params?.requestKeyword?.trim()) query.set('requestKeyword', params.requestKeyword.trim())
  if (params?.responseKeyword?.trim()) query.set('responseKeyword', params.responseKeyword.trim())
  if (params?.startTime?.trim()) query.set('startTime', params.startTime.trim())
  if (params?.endTime?.trim()) query.set('endTime', params.endTime.trim())
  if (params?.httpStatus?.trim()) query.set('httpStatus', params.httpStatus.trim())
  if (params?.channel?.trim()) query.set('channel', params.channel.trim())
  if (params?.lookup?.trim()) query.set('lookup', params.lookup.trim())
  if (params?.before?.trim()) query.set('before', params.before.trim())
  if (params?.limit !== undefined && Number.isFinite(params.limit)) query.set('limit', String(params.limit))
  if (params?.offset !== undefined && Number.isFinite(params.offset)) query.set('offset', String(params.offset))
  const qs = query.toString()
  const path = `/api/admin/call-logs${qs ? `?${qs}` : ''}`
  const data = await request<unknown>('GET', path)
  return normalizeCallLogsResult(data)
}

/**
 * 单条调用日志详情（含脱敏报文）。GET /api/admin/call-logs/{id}?at=&full=
 * full 为 false 时超过 64 KB 的报文只返回前 64 KB（requestPreview / responsePreview）。
 */
export async function getCallLog(id: string, at: string, full = false): Promise<NormalizedEndpointCall> {
  const query = new URLSearchParams()
  if (at) query.set('at', at)
  if (full) query.set('full', 'true')
  const qs = query.toString()
  const data = await request<unknown>('GET', `/api/admin/call-logs/${encodeURIComponent(id)}${qs ? `?${qs}` : ''}`)
  return normalizeEndpointCall(data)
}

/** 调用统计（拒绝计数与大报文接口），仅日志库模式可用。GET /api/admin/call-logs/stats?startTime=&endTime= */
export function getCallLogStats(params?: { startTime?: string; endTime?: string }): Promise<import('../types').CallLogStats> {
  const query = new URLSearchParams()
  if (params?.startTime?.trim()) query.set('startTime', params.startTime.trim())
  if (params?.endTime?.trim()) query.set('endTime', params.endTime.trim())
  const qs = query.toString()
  return request('GET', `/api/admin/call-logs/stats${qs ? `?${qs}` : ''}`)
}

export function analyzeSql(sql: string, method: import('../types').HttpMethod, params?: import('../types').ParamRow[]): Promise<SqlAnalysis> {
  return request('POST', '/api/sql/analyze', { sql, method, params })
}

export function listSqlAssets(appId: string): Promise<import('../types').SqlAsset[]> { return request('GET', `/api/apps/${appId}/sql-assets`) }
export function createSqlAsset(appId: string, body: import('../types').SqlAssetInput): Promise<import('../types').SqlAsset> { return request('POST', `/api/apps/${appId}/sql-assets`, body) }

export interface RefreshEndpointCacheResult {
  cacheReady: boolean
  requestPath?: string
  cacheRefreshedAt?: string | null
  cacheRevisionNumber?: number | null
  message?: string
  [key: string]: unknown
}

export interface RefreshAllPublishedRouteCacheResult {
  cacheReady: boolean
  written: number
  failed: number
  namespace?: string
  message?: string
  [key: string]: unknown
}

export interface PublishedRouteCacheStatus {
  mode?: string
  healthy?: boolean
  hits?: number
  misses?: number
  backfills?: number
  singleFlightWaiters?: number
  backendFailures?: number
  invalidations?: number
  epochConflicts?: number
  rebuilds?: number
  rebuildFailures?: number
  lastRebuildAt?: string | null
  lastRebuildDurationMs?: number
  lastRebuildRouteCount?: number
  lastRebuildWritten?: number
  lastRebuildFailed?: number
  lastFailureAt?: string
  [key: string]: unknown
}

/**
 * 手工刷新指定已发布接口的路由快照缓存。
 * POST /api/apps/{appId}/endpoints/{endpointId}/cache/refresh
 */
export function refreshEndpointCache(appId: string, endpointId: string): Promise<RefreshEndpointCacheResult> {
  return request<RefreshEndpointCacheResult>('POST', `/api/apps/${appId}/endpoints/${endpointId}/cache/refresh`)
}

/**
 * 一键全量刷新并原子切换全部已发布接口缓存。
 * POST /api/cache/published/refresh-all
 */
export function refreshAllPublishedRouteCache(): Promise<RefreshAllPublishedRouteCacheResult> {
  return request<RefreshAllPublishedRouteCacheResult>('POST', '/api/cache/published/refresh-all')
}

/**
 * 查询已发布接口共享缓存运行健康状态（可选）。
 * GET /api/cache/published/status
 */
export function getPublishedRouteCacheStatus(): Promise<PublishedRouteCacheStatus> {
  return request<PublishedRouteCacheStatus>('GET', '/api/cache/published/status')
}

/**
 * 规范化对外基础设施协议端口信息。
 */
export function normalizeTransportInfo(data: unknown): InfraTransportInfo | null {
  if (!data || typeof data !== 'object') return null
  const raw = data as Record<string, unknown>
  const parseScheme = (obj: unknown): TransportSchemeInfo => {
    if (!obj || typeof obj !== 'object') {
      return { enabled: false, port: null, baseUrl: null }
    }
    const r = obj as Record<string, unknown>
    return {
      enabled: Boolean(r.enabled),
      port: typeof r.port === 'number' && Number.isInteger(r.port) ? r.port : null,
      baseUrl: typeof r.baseUrl === 'string' ? r.baseUrl : null,
    }
  }
  return {
    https: parseScheme(raw.https),
    http: parseScheme(raw.http),
  }
}

/**
 * 读取基础设施传输协议（HTTPS / HTTP 端口与外网基址）配置。
 * GET /api/admin/infra/transport
 * 后端 404 或网络异常时静默返回 null，不打断业务流程。
 */
export async function fetchTransportInfo(): Promise<InfraTransportInfo | null> {
  try {
    const data = await request<unknown>('GET', '/api/admin/infra/transport', undefined, 2000)
    return normalizeTransportInfo(data)
  } catch {
    return null
  }
}
