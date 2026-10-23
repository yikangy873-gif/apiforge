import type { PublishedContract } from './publishedContract'
import type { EndpointTestInput } from './testInput'
import type { PathMode, RouteConfig, RouteView } from './endpointRoute'
export type { EndpointTestInput, PathMode, RouteConfig, RouteView }
export type HttpMethod = 'GET' | 'POST' | 'PUT' | 'DELETE'

export type EndpointTransport = 'https' | 'http' | 'both'

export interface TransportSchemeInfo {
  enabled: boolean
  port: number | null
  baseUrl: string | null
}

export interface InfraTransportInfo {
  https: TransportSchemeInfo
  http: TransportSchemeInfo
}

export type ParamType = 'integer' | 'number' | 'string' | 'boolean' | 'null' | 'array' | 'json' | 'jsonb'

export interface ParamRow {
  sourceKey: string
  /** SQL 自动补全的类型未经用户确认；仅本地提示。 */
  typeConfirmed?: boolean
  name: string
  /** 请求取值路径（点分嵌套路径，未配置时读取同名顶层字段） */
  requestPath?: string | null
  type: ParamType
  required: boolean
  nullable?: boolean
  hasDefault?: boolean
  defaultValue?: unknown
  description?: string
  exampleValue?: unknown
  itemType?: 'integer' | 'number' | 'string' | 'boolean'
  /** 契约 source：query | path | body。缺省时试调用按 method 推断（GET→query，POST→body）。 */
  source?: 'query' | 'path' | 'body'
}

export type TestStatus = 'untested' | 'passed' | 'failed' | 'unknown'

/** 返回外形。没有该字段时页面不把它当成已保存。 */
export type ResponseShape = 'rows' | 'array' | 'object'

export type DatasourceStatus = 'untested' | 'connected' | 'stale'

export interface App {
  id: string
  name: string
  code: string
  endpointCount: number
  rowVersion?: number
  createdAt: string
  updatedAt: string
}

export interface AppInput {
  name: string
  code: string
  rowVersion?: number
}

export interface AppUpdateInput extends AppInput {
  rowVersion: number
}

export interface EndpointSummary {
  id: string
  appId: string
  name: string
  path: string
  method: HttpMethod
  pathMode?: PathMode
  successHttpStatus?: number
  transport?: EndpointTransport
  requestPath?: string
  datasourceId: string | null
  datasourceName: string
  testStatus: TestStatus
  revisionId?: string | null
  revisionNumber?: number | null
  testedRevisionId?: string | null
  testedRevisionNumber?: number | null
  publishedRevisionId?: string | null
  publishedRevisionNumber?: number | null
  draftDiffersFromPublished?: boolean
  /** 列表摘要可选；缺省当未发布 */
  published?: boolean
  publishedAt?: string | null
  /** Redis 中该已发布接口配置快照最近一次写入时间 */
  cacheRefreshedAt?: string | null
  /** Redis 中该已发布接口配置快照对应的发布版本 */
  cacheRevisionNumber?: number | null
  /** 列表摘要可选；缺省显示 — */
  responseEncoding?: 'legacy' | 'structured'
  responseShape?: ResponseShape
  /** 是否配置了非空外壳；也可由 responseTemplate 非空推断 */
  hasTemplate?: boolean
  responseTemplate?: string | null
  responseScript?: string | null
  /** 乐观锁版本；列表可能带回 */
  rowVersion?: number
}

export interface WorkflowStep {
  name: string
  type: 'sql' | 'assert'
  sql?: string
  sqlAssetCode?: string
  sqlRevision?: number
  datasourceId?: string
  params?: ParamRow[]
  bindings?: Record<string, unknown>
  output?: 'one' | 'many' | 'none'
  condition?: unknown
  errorCode?: string
  errorMessage?: string
}
export interface WorkflowConfig { schemaVersion?: number; steps: WorkflowStep[]; allowedHeaders?: string[] }
export interface FlowFields { mode?: 'script' | 'workflow'; workflow?: WorkflowConfig; responseMapping?: unknown }
export interface SqlAssetRevision { revision: number; datasourceId: string; sql: string; params: ParamRow[]; createdAt: string }
export interface SqlAsset { id: string; appId: string; code: string; name: string; rowVersion: number; latestRevision: number; revisions: SqlAssetRevision[]; createdAt: string; updatedAt: string }
export interface SqlAssetInput { code: string; name: string; datasourceId: string; sql: string; params: ParamRow[]; rowVersion?: number }

export interface AgentRequirements {
  businessLogic: string
  inputs: string[]
  outputs: string[]
}

export interface AgentContext {
  schemaVersion: 1
  datasourceId: string
  requirements: AgentRequirements
  relations: string[]
}

export interface Endpoint extends FlowFields {
  /** SQL 编辑上下文；不属于可执行 SQL 或发布契约。 */
  selectedTables?: { schema: string; name: string }[]
  publishedContract?: PublishedContract | null
  /** SQL Agent 业务需求上下文（编辑元数据，不进入发布契约或修订指纹） */
  agentContext?: AgentContext | null
  id: string
  appId: string
  name: string
  path: string
  method: HttpMethod
  pathMode?: PathMode
  successHttpStatus?: number
  transport?: EndpointTransport
  requestPath?: string
  contentType: 'application/json'
  datasourceId: string | null
  jsonExample: string
  params: ParamRow[]
  sql: string
  timeoutSec: number
  maxReturnRows: number
  maxAffectedRows: number
  testStatus: TestStatus
  /** 兼容旧字段：阶段3 起与 testedRevisionId / revisionId 同值，不再是时间戳。 */
  testedStamp: string | null
  /** 服务端确认当前修订及数据源配置仍具有有效测试证明。 */
  testCurrent?: boolean
  /** 已保存修订不能发布的原因（后端判定，与发布接口的 blockReasons 同源）；null 表示可以发布。 */
  publishBlock?: PublishBlockReason | null
  /** 当前草稿修订 ID（已保存）。 */
  revisionId?: string | null
  /** 当前草稿版本编号（正安全整数，从 1 开始）。 */
  revisionNumber?: number | null
  /** 最近一次有效测试对应的修订 ID。 */
  testedRevisionId?: string | null
  /** 最近一次有效测试对应的版本编号。 */
  testedRevisionNumber?: number | null
  /** 测试完成时间（ISO）。 */
  testedAt?: string | null
  /** 当前线上生效的修订 ID。 */
  publishedRevisionId?: string | null
  /** 当前线上生效的版本编号。 */
  publishedRevisionNumber?: number | null
  published?: boolean
  publishedAt?: string | null
  callUrl?: string | null
  callUrls?: string[]
  /** 草稿内容是否与已发布快照不同（后端为准）。 */
  draftDiffersFromPublished?: boolean
  willUnpublish?: boolean
  outputFields: string[]
  lastTest: RealScriptTest | null
  /** 详情里有才算已保存。缺省时不要在本地补一个。 */
  responseEncoding?: 'legacy' | 'structured'
  responseShape?: ResponseShape
  /** 详情里有才回显。没有该字段时输入框为空，不要本地补成示例外壳。 */
  responseTemplate?: string
  /** 脚本模式 Groovy 转换脚本，非空时替代 responseShape/template 直接返回脚本 return 值 */
  responseScript?: string
  successCode?: string
  successMessage?: string
  failureCode?: string
  failureMessage?: string
  /** 乐观锁版本（详情必有；保存 PUT 原样带回） */
  rowVersion?: number
  /** 测试工作台请求输入持久化（独立元数据，不进入发布契约或修订指纹） */
  testInput?: EndpointTestInput | null
  createdAt: string
  updatedAt: string
}

export interface EndpointInput extends FlowFields {
  /** 用户手动选中的表，随草稿保存。 */
  selectedTables?: { schema: string; name: string }[]
  name: string
  path: string
  method: HttpMethod
  pathMode?: PathMode
  successHttpStatus?: number
  transport?: EndpointTransport
  datasourceId: string | null
  jsonExample: string
  params: ParamRow[]
  sql: string
  timeoutSec: number
  maxReturnRows: number
  maxAffectedRows: number
  /** 保存时交给现有接口。rows | array | object。 */
  responseEncoding?: 'legacy' | 'structured'
  responseShape?: ResponseShape
  /** 保存时始终带上。空白交空字符串，方便后端清掉外壳、回到 responseShape。 */
  responseTemplate?: string
  /** 脚本模式 Groovy 转换脚本，保存时始终带上。非空时 responseEncoding 应为 structured */
  responseScript?: string
  /** 保存时始终带上。空白用默认 0000 / 成功 / 9999 / 失败。 */
  successCode?: string
  successMessage?: string
  failureCode?: string
  failureMessage?: string
  /** 更新时必传读取到的 rowVersion */
  rowVersion?: number
  /** 测试工作台请求输入持久化 */
  testInput?: EndpointTestInput | null
  /** SQL Agent 业务需求上下文（编辑元数据，不进入发布契约或修订指纹） */
  agentContext?: AgentContext | null
}

export interface EndpointUpdateInput extends EndpointInput {
  rowVersion: number
}

export interface RollbackEndpointInput {
  revisionId: string
  rowVersion: number
}

export interface DatasourceReference {
  appId: string
  appName: string
  endpointId: string
  endpointName: string
  path: string
}

export interface Datasource {
  id: string
  name: string
  dbType: 'postgresql'
  host: string
  port: number
  database: string
  schema: string
  username: string
  options: string
  rowVersion?: number
  status: DatasourceStatus
  references: DatasourceReference[]
  createdAt: string
  updatedAt: string
}

export interface DatasourceInput {
  name: string
  dbType: 'postgresql'
  host: string
  port: number
  database: string
  schema: string
  username: string
  /** 空字符串表示编辑时不修改已保存的密码。密码不会出现在查询结果里。 */
  password?: string
  options: string
  /** 更新时原样带回读取到的 rowVersion */
  rowVersion?: number
}

export interface DatasourceUpdateInput extends DatasourceInput {
  rowVersion: number
}

/** 只有测试连接接口真实返回成功时，页面才会带上这个证明。 */
export interface ConnectionProof {
  token: 'backend'
}

export interface ConnectionTestRequest {
  id?: string
  name: string
  dbType: 'postgresql'
  host: string
  port: number
  database: string
  schema: string
  username: string
  password?: string
  options: string
}

export type ConnectionTestResult =
  | {
      unreachable: true
      ok: false
      reason: string
      request: { method: 'POST'; path: string; bodyFields: string[] }
      responseFields: string[]
    }
  | { unreachable: false; ok: true; proof: ConnectionProof }
  | { unreachable: false; ok: false; reason: string }

export interface DeleteDatasourceResult {
  deleted: boolean
  references: DatasourceReference[]
}

export type StatementRunStatus = 'success' | 'failed' | 'unknown' | 'skipped'

export interface StatementTestResult {
  index: number
  status: StatementRunStatus
  affectedRows: number | null
  returnedFields: string[]
  message?: string
}

export type LimitExceeded = 'timeout' | 'maxReturnRows' | 'maxAffectedRows'

/** 后端真实返回的测试结果。测试不提交事务。 */
export type TransactionStatus = 'not_started' | 'committed' | 'rolled_back' | 'unknown' | 'not_applicable'

export interface RealScriptTest {
  workflowSteps?: { name: string; status: string; durationMs?: number; affectedRows?: number; data?: unknown; error?: string }[]
  failedStep?: string

  field?: string
  unreachable: false
  /** 契约要求测试不提交。页面原样使用后端返回值，不改写成 false。 */
  committed: boolean
  outcome: 'passed' | 'failed' | 'unknown'
  rolledBack: boolean
  /** 后端如实返回；缺省时不本地推算。 */
  transactionStatus?: TransactionStatus
  limitExceeded: LimitExceeded | null
  statements: StatementTestResult[]
  outputFields: string[]
  externalCallsPossible?: boolean
  message?: string
  revisionId?: string
  revisionNumber?: number | null
  testedRevisionNumber?: number | null
  testedAt?: string
  requestId?: string
  /**
   * 测试结果行数据 / 正式信封中的 data。Bay 补齐前可能缺省；
   * 有则结果区优先展示，不在前端伪造。
   */
  data?: unknown
  /** 正式信封 code（若 /test 已带回）。 */
  code?: string | number
  /** 后端原始响应体，供「完整测试 JSON」展示；不参与发布判定。 */
  raw?: unknown
  result?: {
    statementIndex: number | null
    columns: { name: string; dbType: string; jsonType: string; nullable: boolean | null }[]
    rows: Record<string, unknown>[]
    rowCount: number
    previewTruncated: boolean
  }
  responsePreview?: { status: number; body: unknown; omitted: boolean }
  durationMs?: number
  source?: string
  draft?: boolean
}

export type ScriptTestResult =
  | {
      unreachable: true
      reason: string
      request: { method: 'POST'; path: string; bodyFields: string[] }
      responseFields: string[]
    }
  | RealScriptTest

export interface SqlAnalysis {
  parameters: string[]
  statements: { index: number; kind: 'read' | 'write' | 'unsupported'; predictedColumns: string[] | null }[]
  diagnostics: { code: string; severity: string; message: string; field?: string | null; statementIndex: number | null;
    range: { startLine: number; startColumn: number; endLine: number; endColumn: number } | null }[]
  status: 'valid' | 'invalid' | 'unverified'
}

export interface ScriptTestRequest extends FlowFields {
  headers?: Record<string, string>
  query?: Record<string, unknown>
  draft?: boolean
  revisionId?: string
  responseEncoding?: 'legacy' | 'structured'
  responseShape?: ResponseShape
  responseTemplate?: string
  responseScript?: string
  successCode?: string
  successMessage?: string
  failureCode?: string
  failureMessage?: string
  pathMode?: PathMode
  path?: string
  successHttpStatus?: number
  transport?: EndpointTransport
  requestPath?: string
  method: HttpMethod
  datasourceId: string
  sql: string
  params: ParamRow[]
  /** 本次请求 JSON，不是配置示例的替身。示例值不能写进 SQL。 */
  payload: unknown
  timeoutSec: number
  maxReturnRows: number
  maxAffectedRows: number
  allowExternalCalls?: boolean
}

export interface PublishBlockReason {
  code: string
  message: string
}

export interface PublishResult {
  ok: boolean
  blocked: boolean
  message: string
  code?: string
  field?: string
  expectedRevisionId?: string
  currentRevisionId?: string
  /** 发布成功时后端返回的正式调用地址，如 POST http://127.0.0.1:18080/api/open/... */
  callUrl?: string
  callUrls?: string[]
  method?: string
  path?: string
  pathMode?: PathMode
  successHttpStatus?: number
  transport?: EndpointTransport
  requestPath?: string
  revisionId?: string
  revisionNumber?: number | null
  publishedRevisionId?: string
  publishedRevisionNumber?: number | null
  publishedAt?: string
  publishedContract?: PublishedContract | null
  releaseId?: string
  blockReasons: PublishBlockReason[]
  requestId?: string
}

/** 正式调用记录（字段名以 Bay 为准；前端兼容常见别名） */
export interface EndpointCall {
  requestId?: string
  durable?: boolean
  time?: string
  at?: string
  createdAt?: string
  method?: string
  path?: string
  clientAddress?: string
  clientIp?: string
  remoteAddr?: string
  params?: unknown
  requestParams?: unknown
  requestBody?: unknown
  responseBody?: unknown
  response?: unknown
  result?: string
  outcome?: string
  code?: string | number
  httpStatus?: number
  status?: number
  durationMs?: number
  duration?: number
  rowOrAffectedCount?: number
  rowCount?: number
  affectedRows?: number
  failureReason?: string
  reason?: string
  message?: string
  test?: boolean
  isTest?: boolean
}

export interface EndpointCallsResult {
  calls: EndpointCall[]
  persistence?: CallLogPersistence
  /** 后端不可用或未实现时的说明；有值时页面展示空状态+原因，不造假数据 */
  unavailableReason?: string
}

export interface AdminCallLog {
  id?: string
  requestId?: string
  durable?: boolean
  at?: string
  time?: string
  appId?: string
  appCode?: string
  appName?: string
  endpointId?: string
  endpointName?: string
  method?: string
  path?: string
  revisionId?: string
  revisionNumber?: number | null
  clientAddress?: string
  clientIp?: string
  requestParams?: unknown
  params?: unknown
  outcome?: string
  result?: string
  resultCode?: string | number
  code?: string | number
  httpStatus?: number
  durationMs?: number
  rowCount?: number
  rowOrAffectedCount?: number
  errorMessage?: string
  errorId?: string
  test?: boolean
  source?: string
}

/** Missing or invalid legacy metadata stays unconfirmed rather than becoming a success. */
export interface CallLogPersistence {
  durable: boolean | null
  failureCount: number | null
  pendingCount: number | null
  pendingLimit: number | null
  droppedCount: number | null
  lastFailureAt: string | null
  lastFailureCode: string | null
  /** 'postgres' 表示日志写入日志库；文件模式不返回 */
  store?: string
  /** 日志库写入状态（仅日志库模式） */
  database?: CallLogDatabaseStatus
}

/** 日志库写入状态：后台写库、本地缓冲与丢弃计数 */
export interface CallLogDatabaseStatus {
  ready: boolean | null
  lastError: string | null
  maintenanceError: string | null
  unshippedBytes: number | null
  lagMillis: number | null
  droppedCount: number | null
  lastDroppedAt: string | null
  full: boolean | null
  onBufferFull: string | null
}

/** 调用统计：拒绝计数与大报文接口（日志库模式） */
export interface CallLogStats {
  range: CallLogsRange
  rejections: {
    total: number
    byReason: Record<string, number>
    byChannel: Record<string, number>
    byEndpoint: Record<string, number>
    rows: { reason: string; channel: string; endpointId: string | null; count: number }[]
  }
  largePayloadThresholdBytes: number
  largePayloads: {
    endpointId: string | null
    appName?: string
    endpointName?: string
    method?: string
    path?: string
    calls: number
    largeRequests: number
    largeResponses: number
    maxRequestBytes?: number
    maxResponseBytes?: number
    avgResponseBytes?: number
    lastAt: string
  }[]
}

export interface CallLogsRange {
  start: string
  end: string
  /** 未传开始时间，由后端按默认范围（最近 24 小时等）查询 */
  defaulted: boolean
}

export interface CallLogsResult {
  items: import('./open/call').NormalizedEndpointCall[]
  total: number
  limit: number
  offset: number
  /** 总数超过 1 万时为 true，total 停在 10000 */
  totalCapped?: boolean
  /** 下一页游标（日志库模式），超过 1 万条后用它往后翻 */
  nextBefore?: string | null
  range?: CallLogsRange
  persistence?: CallLogPersistence
}

export interface ListCallLogsParams {
  appId?: string
  endpointId?: string
  outcome?: string
  appKeyword?: string
  endpointKeyword?: string
  payloadKeyword?: string
  requestKeyword?: string
  responseKeyword?: string
  startTime?: string
  endTime?: string
  httpStatus?: string
  channel?: string
  /** 按 requestId 或 errorId 精确定位 */
  lookup?: string
  before?: string
  limit?: number
  offset?: number
}

/** GET …/revisions 单行摘要 */
export interface RevisionSummary {
  revisionId: string
  revisionNumber?: number | null
  stamp?: string | null
  method?: string | null
  path?: string | null
  pathMode?: PathMode
  successHttpStatus?: number
  transport?: EndpointTransport
  requestPath?: string
  sqlPreview?: string | null
  published?: boolean
  currentDraft?: boolean
  createdAt?: string | null
  publishedAt?: string | null
}

export interface RevisionDetail {
  revisionId: string
  revisionNumber?: number | null
  published?: boolean
  currentDraft?: boolean
  mode?: 'script' | 'workflow'
  method: HttpMethod
  path: string
  pathMode?: PathMode
  successHttpStatus?: number
  transport?: EndpointTransport
  requestPath?: string
  contentType?: string
  datasourceId?: string | null
  datasourceName?: string
  timeoutSec?: number
  jsonExample?: string
  params?: ParamRow[]
  responseEncoding?: 'legacy' | 'structured'
  responseShape?: ResponseShape
  responseTemplate?: string
  responseScript?: string
  successCode?: string
  successMessage?: string
  failureCode?: string
  failureMessage?: string
  createdAt?: string | null
  publishedAt?: string | null
}

export interface RevisionTestRequest {
  payload?: Record<string, unknown> | unknown
  headers?: Record<string, string>
  query?: Record<string, unknown>
  allowExternalCalls?: boolean
}

/** POST …/rollback 成功体：endpoint 详情 + 提示字段 */
export interface RollbackResult extends Endpoint {
  ok?: boolean
  rolledBackFromRevisionId?: string
  rolledBackFromRevisionNumber?: number | null
  cacheReady?: boolean
  cacheRefreshedAt?: string | null
  cacheRevisionNumber?: number | null
  message?: string
}
