/**
 * 公共 Agent 管理端 API 客户端与内存会话
 *
 * 遵循合同：
 * - 免登录模式由后端返回 mode: "local-single-user"，前端不硬编码用户口令
 * - X-CSRF-Token 仅保存在内存中，严禁写入 localStorage / sessionStorage
 * - 所有变更请求（POST/PUT/DELETE）自动携带内存中的 X-CSRF-Token
 */

export interface AdminSession {
  username: string
  mode?: string
  csrfToken: string
}

export interface SqlSpecification {
  scope: string
  readOnly: boolean
  contractVersion: string
  prompt: string
}

export type Protocol = 'chat_completions' | 'responses'
export type AuthMode = 'bearer' | 'none'
export type OutputMode = 'json_schema' | 'json_object' | 'text'
export type ReasoningEffort = '' | 'low' | 'medium' | 'high'
export type TestStatus = 'untested' | 'passed' | 'failed'

export interface Connection {
  id: string
  name: string
  protocol: Protocol
  baseUrl: string
  modelId: string
  authMode: AuthMode
  outputMode: OutputMode
  timeoutSec: number
  maxOutputTokens: number
  reasoningEffort: ReasoningEffort
  enabled: boolean
  credentialConfigured: boolean
  connectionTest: TestStatus
  outputTest: TestStatus
  testedAt: string | null
  version: number
}

export interface ConnectionFormData {
  id?: string
  name: string
  protocol: Protocol
  baseUrl: string
  modelId: string
  authMode: AuthMode
  apiKey?: string
  clearApiKey?: boolean
  outputMode: OutputMode
  timeoutSec: number
  maxOutputTokens: number
  reasoningEffort: ReasoningEffort
  enabled: boolean
  version?: number
}

export interface ConnectionWritePayload {
  name: string
  protocol: Protocol
  baseUrl: string
  modelId: string
  authMode: AuthMode
  outputMode: OutputMode
  timeoutSec: number
  maxOutputTokens: number
  reasoningEffort: ReasoningEffort
  enabled: boolean
  version?: number
  apiKey?: string
  clearApiKey?: boolean
}

/**
 * 按照后端 Catalog.saveProfile 白名单构造写请求体，严格排除 id（id 仅在 URL 中传递）
 */
export function toConnectionPayload(data: ConnectionFormData | Partial<Connection>): ConnectionWritePayload {
  const payload: ConnectionWritePayload = {
    name: String(data.name || '').trim(),
    protocol: data.protocol || 'chat_completions',
    baseUrl: String(data.baseUrl || '').trim(),
    modelId: String(data.modelId || '').trim(),
    authMode: data.authMode || 'bearer',
    outputMode: data.outputMode || 'json_schema',
    timeoutSec: Number(data.timeoutSec) || 45,
    maxOutputTokens: Number(data.maxOutputTokens) || 8192,
    reasoningEffort: (data.reasoningEffort as ReasoningEffort) || '',
    enabled: Boolean(data.enabled),
  }

  if (data.version !== undefined && data.version !== null) {
    payload.version = Number(data.version)
  }

  const formData = data as ConnectionFormData
  const trimmedKey = formData.apiKey?.trim()
  if (trimmedKey) {
    payload.apiKey = trimmedKey
  }

  if (formData.clearApiKey) {
    payload.clearApiKey = true
  }

  return payload
}

export interface ConnectionTestResult {
  passed: boolean
  message: string
  latencyMs: number
}

export interface AdminClient {
  id: string
  name: string
  tenantIds: string[]
  modelProfileIds: string[]
  enabled: boolean
  maxConcurrent: number
  agentIds: string[]
  version: number
  createdAt: string
}

export interface AgentInfo {
  id: string
  name: string
  available: boolean
  contractVersion: string
}

export interface AgentSetting {
  clientId: string
  tenantId: string
  modelProfileId: string
  enabled: boolean
  version: number
}

export interface AgentSettingPayload {
  clientId: string
  tenantId: string
  modelProfileId: string
  enabled: boolean
  version?: number
}

export class AdminApiError extends Error {
  status: number
  code: string
  requestId: string

  constructor(status: number, message: string, code = 'ERROR', requestId = '') {
    super(message)
    this.name = 'AdminApiError'
    this.status = status
    this.code = code
    this.requestId = requestId
  }
}

// 内存中的会话与 CSRF Token（绝不写入持久化存储）
let inMemorySession: AdminSession | null = null

export function getStoredSession(): AdminSession | null {
  return inMemorySession
}

export function setStoredSession(session: AdminSession | null) {
  inMemorySession = session
}

export function clearStoredSession() {
  inMemorySession = null
}

export function getStoredCsrfToken(): string | null {
  return inMemorySession?.csrfToken ?? null
}

interface RequestOptions extends RequestInit {
  params?: Record<string, string | number | boolean | undefined | null>
}

async function adminRequest<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const { params, headers: customHeaders, ...fetchInit } = options
  const method = (fetchInit.method || 'GET').toUpperCase()

  let url = path
  if (params) {
    const searchParams = new URLSearchParams()
    for (const [key, value] of Object.entries(params)) {
      if (value !== undefined && value !== null) {
        searchParams.append(key, String(value))
      }
    }
    const queryString = searchParams.toString()
    if (queryString) {
      url += (url.includes('?') ? '&' : '?') + queryString
    }
  }

  const headers: Record<string, string> = {
    Accept: 'application/json',
    ...(customHeaders as Record<string, string>),
  }

  if (fetchInit.body && typeof fetchInit.body === 'string') {
    headers['Content-Type'] = 'application/json'
  }

  // 针对写请求携带内存中的 X-CSRF-Token
  const csrfToken = getStoredCsrfToken()
  if (['POST', 'PUT', 'DELETE', 'PATCH'].includes(method) && csrfToken) {
    headers['X-CSRF-Token'] = csrfToken
  }

  const response = await fetch(url, {
    ...fetchInit,
    headers,
    credentials: 'same-origin',
  })

  if (response.status === 204) {
    return undefined as unknown as T
  }

  if (!response.ok) {
    let errorCode = 'ERROR'
    let errorMessage = `请求失败: HTTP ${response.status}`
    let requestId = response.headers.get('x-request-id') || ''

    try {
      const data = await response.json()
      if (data && typeof data === 'object') {
        errorCode = data.code || errorCode
        errorMessage = data.message || errorMessage
        requestId = data.requestId || requestId
      }
    } catch {
      // 无法解析为 JSON，保留 HTTP 状态文本
      if (response.status === 401) {
        errorMessage = '管理服务会话已失效或未开启单用户免登录'
        errorCode = 'UNAUTHORIZED'
      } else if (response.status === 503) {
        errorMessage = '公共 Agent 服务不可用或尚未就绪'
        errorCode = 'SERVICE_UNAVAILABLE'
      }
    }

    throw new AdminApiError(response.status, errorMessage, errorCode, requestId)
  }

  const contentType = response.headers.get('content-type')
  if (contentType && contentType.includes('application/json')) {
    return (await response.json()) as T
  }

  return (await response.text()) as unknown as T
}

/** 获取管理会话并缓存 CSRF Token 到内存 */
export async function getSession(): Promise<AdminSession> {
  const session = await adminRequest<AdminSession>('/admin/v1/session')
  setStoredSession(session)
  return session
}

/** 退出当前会话并清理内存 */
export async function logout(): Promise<void> {
  try {
    await adminRequest<void>('/admin/v1/session', { method: 'DELETE' })
  } finally {
    clearStoredSession()
  }
}

/** 获取全局只读 SQL 规范 */
export async function getSqlSpecification(): Promise<SqlSpecification> {
  return adminRequest<SqlSpecification>('/admin/v1/sql-specification')
}

/** 模型连接列表 */
export async function listModelConnections(): Promise<Connection[]> {
  return adminRequest<Connection[]>('/admin/v1/model-connections')
}

/** 创建模型连接 */
export async function createModelConnection(data: ConnectionFormData): Promise<Connection> {
  return adminRequest<Connection>('/admin/v1/model-connections', {
    method: 'POST',
    body: JSON.stringify(toConnectionPayload(data)),
  })
}

/** 更新模型连接 */
export async function updateModelConnection(id: string, data: ConnectionFormData): Promise<Connection> {
  return adminRequest<Connection>(`/admin/v1/model-connections/${encodeURIComponent(id)}`, {
    method: 'PUT',
    body: JSON.stringify(toConnectionPayload(data)),
  })
}

/** 删除模型连接（需要传递乐观锁版本号） */
export async function deleteModelConnection(id: string, version: number): Promise<void> {
  return adminRequest<void>(`/admin/v1/model-connections/${encodeURIComponent(id)}`, {
    method: 'DELETE',
    params: { version },
  })
}

/** 测试模型连接（连接测试或输出测试，使用服务端已保存的配置） */
export async function testModelConnection(
  id: string,
  kind: 'connection' | 'output'
): Promise<ConnectionTestResult> {
  return adminRequest<ConnectionTestResult>(`/admin/v1/model-connections/${encodeURIComponent(id)}/test`, {
    method: 'POST',
    body: JSON.stringify({ kind }),
  })
}

/** 测试表单上尚未保存的配置（先测试、后保存）：不写入服务端；两项都通过后保存同一份配置即记为已测试 */
export async function testDraftModelConnection(
  data: ConnectionFormData,
  kind: 'connection' | 'output'
): Promise<ConnectionTestResult> {
  const { name: _name, enabled: _enabled, version: _version, ...config } = toConnectionPayload(data)
  return adminRequest<ConnectionTestResult>('/admin/v1/model-connections/draft-test', {
    method: 'POST',
    body: JSON.stringify({ kind, ...(data.id ? { id: data.id } : {}), ...config }),
  })
}

/** 接入系统 Client 列表 */
export async function listAdminClients(): Promise<AdminClient[]> {
  return adminRequest<AdminClient[]>('/admin/v1/clients')
}

/** 获取 Agent 列表 */
export async function listAgents(): Promise<AgentInfo[]> {
  return adminRequest<AgentInfo[]>('/admin/v1/agents')
}

/** 获取 SQL Agent 设置列表 */
export async function getSqlAgentSettings(): Promise<AgentSetting[]> {
  return adminRequest<AgentSetting[]>('/admin/v1/agents/sql-interface/settings')
}

/** 保存 SQL Agent 设置 */
export async function saveSqlAgentSetting(setting: AgentSettingPayload): Promise<AgentSetting> {
  return adminRequest<AgentSetting>('/admin/v1/agents/sql-interface/settings', {
    method: 'PUT',
    body: JSON.stringify(setting),
  })
}
