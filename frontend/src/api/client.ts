/**
 * 页面只通过这里访问数据。
 * 没配 VITE_API_BASE 时，浏览器请求同源的契约路径 /api/...
 * Vite 开发服务器把 /api 转到 http://127.0.0.1:18080（后端没有 CORS）。
 * 不在浏览器里的调用直接打 18080。不再把应用、接口、数据源、测试、发布落到 localStorage。
 * 密码只放在请求体里，不写日志，也不从响应里回显。
 */
export type { PublishResult } from '../types'
import type {
  App,
  ConnectionProof,
  ConnectionTestRequest,
  ConnectionTestResult,
  Datasource,
  DatasourceInput,
  DatasourceReference,
  DeleteDatasourceResult,
  Endpoint,
  EndpointCall,
  EndpointCallsResult,
  EndpointInput,
  EndpointSummary,
  PublishResult,
  RealScriptTest,
  RevisionSummary,
  RollbackResult,
  ScriptTestRequest,
  ScriptTestResult,
  SqlAnalysis,
} from '../types'
import type { PublishedContract } from '../publishedContract'
import { extractEndpointCalls } from '../open/call'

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
    reason: reason || '测试整份脚本没有连上后端，没有执行，也没有当成测过。不会自动再请求一次。',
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

/** 只发一次。204 空响应不当成失败。不打印请求体，避免密码进日志。 */
async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = {}
  let payload: string | undefined
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json'
    payload = JSON.stringify(body)
  }
  let res: Response
  try {
    res = await fetch(`${apiBase()}${path}`, { method, headers, body: payload })
  } catch (error) {
    if (isNetworkError(error)) {
      const wrapped = new TypeError(error instanceof Error ? error.message : 'Failed to fetch')
      throw wrapped
    }
    throw error
  }
  const headerRequestId = res.headers.get('X-Request-Id') || res.headers.get('x-request-id')
  if (res.status === 204) return undefined as T
  const text = await res.text()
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

function asScriptTest(data: unknown): RealScriptTest | null {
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
    testedAt?: unknown
    requestId?: unknown
    result?: RealScriptTest['result']
    responsePreview?: RealScriptTest['responsePreview']
    field?: unknown
    workflowSteps?: RealScriptTest['workflowSteps']
    failedStep?: string
    data?: unknown
    code?: unknown
  }
  if (row.outcome !== 'passed' && row.outcome !== 'failed' && row.outcome !== 'unknown') return null
  if (typeof row.committed !== 'boolean') return null
  if (!Array.isArray(row.statements) || !Array.isArray(row.outputFields)) return null
  const limit = row.limitExceeded
  if (limit !== null && limit !== 'timeout' && limit !== 'maxReturnRows' && limit !== 'maxAffectedRows') return null
  const tx = row.transactionStatus
  const transactionStatus =
    tx === 'not_started' || tx === 'committed' || tx === 'rolled_back' || tx === 'unknown' ? tx : undefined
  const parsed: RealScriptTest = {
    unreachable: false,
    committed: row.committed,
    outcome: row.outcome,
    rolledBack: Boolean(row.rolledBack),
    transactionStatus,
    limitExceeded: limit,
    statements: row.statements as RealScriptTest['statements'],
    outputFields: row.outputFields.filter((item): item is string => typeof item === 'string'),
    message: typeof row.message === 'string' ? row.message : undefined,
    revisionId: typeof row.revisionId === 'string' ? row.revisionId : undefined,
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
  return parsed
}

export function listApps(): Promise<App[]> {
  return request('GET', '/api/apps')
}

export function createApp(body: { name: string; code: string }): Promise<App> {
  return request('POST', '/api/apps', body)
}

export function getApp(id: string): Promise<App> {
  return request('GET', `/api/apps/${id}`)
}

export function updateApp(id: string, body: { name: string; code: string }): Promise<App> {
  return request('PUT', `/api/apps/${id}`, body)
}

export function deleteApp(id: string): Promise<void> {
  return request('DELETE', `/api/apps/${id}`)
}

export function listEndpoints(appId: string): Promise<EndpointSummary[]> {
  return request('GET', `/api/apps/${appId}/endpoints`)
}

export function getEndpoint(appId: string, endpointId: string): Promise<Endpoint> {
  return request('GET', `/api/apps/${appId}/endpoints/${endpointId}`)
}

export function createEndpoint(appId: string, body: EndpointInput): Promise<Endpoint> {
  return request('POST', `/api/apps/${appId}/endpoints`, body)
}

export function updateEndpoint(appId: string, endpointId: string, body: EndpointInput): Promise<Endpoint> {
  return request('PUT', `/api/apps/${appId}/endpoints/${endpointId}`, body)
}

export function deleteEndpoint(appId: string, endpointId: string): Promise<void> {
  return request('DELETE', `/api/apps/${appId}/endpoints/${endpointId}`)
}

/** 修订历史（含已归档快照与当前草稿）。 */
export function listRevisions(appId: string, endpointId: string): Promise<RevisionSummary[]> {
  return request('GET', `/api/apps/${appId}/endpoints/${endpointId}/revisions`)
}

/**
 * 回退到历史 revisionId：服务端复制为新草稿（untested），线上 publishedSnapshot 不变。
 * 成功后需再测再发。
 */
export function rollbackEndpoint(
  appId: string,
  endpointId: string,
  body: { revisionId: string },
): Promise<RollbackResult> {
  return request('POST', `/api/apps/${appId}/endpoints/${endpointId}/rollback`, body)
}

export function listDatasources(): Promise<Datasource[]> {
  return request('GET', '/api/datasources')
}

export function getDatasource(id: string): Promise<Datasource> {
  return request('GET', `/api/datasources/${id}`)
}

export function createDatasource(body: DatasourceInput, _proof?: ConnectionProof): Promise<Datasource> {
  return request('POST', '/api/datasources', body)
}

export function updateDatasource(id: string, body: DatasourceInput, _proof?: ConnectionProof): Promise<Datasource> {
  return request('PUT', `/api/datasources/${id}`, body)
}

export function invalidateDatasource(id: string): Promise<Datasource> {
  return request('POST', `/api/datasources/${id}/invalidate`)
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
  const path = `/api/apps/${appId}/endpoints/${endpointId}/test`
  try {
    const data = await request<unknown>('POST', path, body)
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

function normalizePublishResult(data: unknown): PublishResult {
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
  const publishedContract = row.publishedContract && typeof row.publishedContract === 'object'
    ? (row.publishedContract as PublishedContract)
    : undefined

  return {
    ok: row.ok === true,
    blocked: row.blocked === true || blockReasons.length > 0 || code === 'PUBLISH_REVISION_CONFLICT',
    message: typeof row.message === 'string' ? row.message : '',
    code,
    field,
    expectedRevisionId,
    currentRevisionId,
    callUrl: typeof row.callUrl === 'string' ? row.callUrl : undefined,
    method: typeof row.method === 'string' ? row.method : undefined,
    path: typeof row.path === 'string' ? row.path : undefined,
    revisionId: typeof row.revisionId === 'string' ? row.revisionId : undefined,
    publishedRevisionId: typeof row.publishedRevisionId === 'string' ? row.publishedRevisionId : undefined,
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
  try {
    res = await fetch(`${apiBase()}${built.url}`, built.init)
  } catch (error) {
    if (isNetworkError(error)) return { ok: false, status: 0, text: '', data: null, requestId: null }
    throw error
  }
  const headerRequestId = res.headers.get('X-Request-Id') || res.headers.get('x-request-id')
  const text = await res.text()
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
    return { calls: extractEndpointCalls(data) as EndpointCall[] }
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

export function analyzeSql(sql: string, method: 'POST' | 'GET', params?: import('../types').ParamRow[]): Promise<SqlAnalysis> {
  return request('POST', '/api/sql/analyze', { sql, method, params })
}

export function listSqlAssets(appId: string): Promise<import('../types').SqlAsset[]> { return request('GET', `/api/apps/${appId}/sql-assets`) }
export function getSqlAsset(appId: string, id: string): Promise<import('../types').SqlAsset> { return request('GET', `/api/apps/${appId}/sql-assets/${id}`) }
export function createSqlAsset(appId: string, body: import('../types').SqlAssetInput): Promise<import('../types').SqlAsset> { return request('POST', `/api/apps/${appId}/sql-assets`, body) }
export function updateSqlAsset(appId: string, id: string, body: import('../types').SqlAssetInput): Promise<import('../types').SqlAsset> { return request('PUT', `/api/apps/${appId}/sql-assets/${id}`, body) }
export function deleteSqlAsset(appId: string, id: string): Promise<void> { return request('DELETE', `/api/apps/${appId}/sql-assets/${id}`) }
export function sqlAssetReferences(appId: string, id: string): Promise<import('../types').SqlAssetReference[]> { return request('GET', `/api/apps/${appId}/sql-assets/${id}/references`) }
export function testSqlAsset(appId: string, id: string, revision: number, payload: unknown): Promise<RealScriptTest> { return request('POST', `/api/apps/${appId}/sql-assets/${id}/test`, {revision,payload}) }
