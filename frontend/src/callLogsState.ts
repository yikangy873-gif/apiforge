import type { App, EndpointSummary, CallLogPersistence } from './types'
import type { NormalizedEndpointCall } from './open/call'

export type CallLogOutcomeFilter = 'all' | 'success' | 'failed' | 'unknown'

export function callLogPersistenceWarning(status?: CallLogPersistence | null): string {
  if (!status) return ''
  if (status.database) return callLogDatabaseWarning(status.database)
  const pending = status.pendingCount ?? 0
  const dropped = status.droppedCount ?? 0
  if (status.durable !== false && pending === 0 && dropped === 0) return ''
  const details: string[] = []
  if (pending > 0) details.push(`${pending} 条等待保存`)
  if (dropped > 0) details.push(`${dropped} 条未保留`)
  return `日志保存异常，当前列表可能不完整。${details.length ? `${details.join('，')}。` : ''}刷新可查看保存状态；请勿因日志缺失重复提交请求。`
}

function formatBytes(bytes: number): string {
  if (bytes >= 1024 * 1024 * 1024) return `${(bytes / 1024 / 1024 / 1024).toFixed(1)} GB`
  if (bytes >= 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)} MB`
  if (bytes >= 1024) return `${Math.round(bytes / 1024)} KB`
  return `${bytes} B`
}

/** 日志库模式：写库失败时日志先存在本地缓冲；缓冲写满后按配置丢弃或拒绝调用。 */
function callLogDatabaseWarning(db: NonNullable<CallLogPersistence['database']>): string {
  const parts: string[] = []
  const backlog = db.unshippedBytes ?? 0
  const lagSeconds = Math.round((db.lagMillis ?? 0) / 1000)
  if (db.ready === false || db.lastError) {
    parts.push(`日志库暂时写不进去${db.lastError ? `（${db.lastError}）` : ''}，新日志先存在本地缓冲${backlog > 0 ? `（${formatBytes(backlog)}）` : ''}，恢复后自动补写，列表暂时看不到最新的调用。`)
  } else if (lagSeconds >= 60) {
    parts.push(`日志写库延迟约 ${lagSeconds} 秒，最新的调用稍后才会出现在列表里。`)
  }
  const dropped = db.droppedCount ?? 0
  if (dropped > 0) {
    parts.push(`本地缓冲曾经写满，已有 ${dropped} 条日志未保存${db.lastDroppedAt ? `（最近一次 ${db.lastDroppedAt}）` : ''}。`)
  }
  if (db.full && db.onBufferFull === 'reject') parts.push('当前缓冲已满，新调用会返回 429，直到日志写入恢复。')
  return parts.join('')
}

/** 日志库模式下精确计数与按页码跳转的上限，超过后只能“下一页”往后翻。 */
export const COUNT_CAP = 10000

export interface CallLogsFilter {
  appId: string
  endpointId: string
  outcome: CallLogOutcomeFilter
  page: number
  appKeyword?: string
  endpointKeyword?: string
  payloadKeyword?: string
  requestKeyword?: string
  responseKeyword?: string
  startTime?: string
  endTime?: string
  httpStatus?: string
  channel?: string
  lookup?: string
  pageSize?: number
}

export const PAGE_SIZE = 50
/** Java 32位 signed int 最大值 2147483647 */
export const MAX_JAVA_INT = 2147483647
/** 固定 pageSize=50 下，(page - 1) * 50 不超过 MAX_JAVA_INT 的最大合法页码 */
export const MAX_SUPPORTED_PAGE = Math.floor(MAX_JAVA_INT / PAGE_SIZE) + 1

/**
 * 严格校验页码：必须是正安全整数（拒绝 2abc、2.5、小数、负数等），
 * 且 (page - 1) * 50 不能超出 Java signed int 范围，防止后端计算 offset 时溢出报 400。
 * 非法则安全回落第 1 页。
 */
export function parsePageNumber(value: unknown): number {
  if (typeof value === 'number') {
    if (Number.isSafeInteger(value) && value >= 1 && value <= MAX_SUPPORTED_PAGE) {
      return value
    }
    return 1
  }
  if (typeof value === 'string') {
    const text = value.trim()
    if (!/^[1-9]\d*$/.test(text)) {
      return 1
    }
    const num = Number(text)
    if (Number.isSafeInteger(num) && num >= 1 && num <= MAX_SUPPORTED_PAGE) {
      return num
    }
    return 1
  }
  return 1
}

/**
 * 解析 URL query 变为组件强类型筛选状态。
 * 未知 outcome 回落 'all'，页码严格校验避免 offset 溢出。
 */
export function parseCallLogsQuery(query: Record<string, unknown>): CallLogsFilter {
  const appId = typeof query.appId === 'string' ? query.appId.trim() : ''
  const endpointId = typeof query.endpointId === 'string' ? query.endpointId.trim() : ''
  const rawOutcome = typeof query.outcome === 'string' ? query.outcome.trim().toLowerCase() : 'all'
  const outcome: CallLogOutcomeFilter =
    rawOutcome === 'success' || rawOutcome === 'failed' || rawOutcome === 'unknown' ? rawOutcome : 'all'

  const page = parsePageNumber(query.page)
  const result: CallLogsFilter = { appId, endpointId, outcome, page }

  const appKeyword = typeof query.appKeyword === 'string' ? query.appKeyword.trim() : ''
  const endpointKeyword = typeof query.endpointKeyword === 'string' ? query.endpointKeyword.trim() : ''
  const payloadKeyword = typeof query.payloadKeyword === 'string' ? query.payloadKeyword.trim() : ''
  const requestKeyword = typeof query.requestKeyword === 'string' ? query.requestKeyword.trim() : ''
  const responseKeyword = typeof query.responseKeyword === 'string' ? query.responseKeyword.trim() : ''
  const startTime = typeof query.startTime === 'string' ? query.startTime.trim() : ''
  const endTime = typeof query.endTime === 'string' ? query.endTime.trim() : ''

  if (appKeyword) result.appKeyword = appKeyword
  if (endpointKeyword) result.endpointKeyword = endpointKeyword
  if (payloadKeyword) result.payloadKeyword = payloadKeyword
  if (requestKeyword) result.requestKeyword = requestKeyword
  if (responseKeyword) result.responseKeyword = responseKeyword
  if (startTime) result.startTime = startTime
  if (endTime) result.endTime = endTime
  const httpStatus = typeof query.httpStatus === 'string' ? query.httpStatus.trim() : ''
  if (/^[1-5]\d{2}$/.test(httpStatus)) result.httpStatus = httpStatus
  const channel = typeof query.channel === 'string' ? query.channel.trim() : ''
  if (channel === 'local' || channel === 'public_https' || channel === 'public_http') result.channel = channel
  const lookup = typeof query.lookup === 'string' ? query.lookup.trim() : ''
  if (lookup) result.lookup = lookup
  if (query.pageSize !== undefined) {
    const size = typeof query.pageSize === 'number' ? query.pageSize : Number(String(query.pageSize).trim())
    if (size === 10 || size === 20 || size === 50) {
      result.pageSize = size
    }
  }

  return result
}

/**
 * 序列化筛选状态至 URL query 对象。
 * 空值和默认值均予以省略，保持 URL 整洁规范。
 */
export function serializeCallLogsQuery(filter: {
  appId?: string
  endpointId?: string
  outcome?: string
  page?: number
  appKeyword?: string
  endpointKeyword?: string
  payloadKeyword?: string
  requestKeyword?: string
  responseKeyword?: string
  startTime?: string
  endTime?: string
  httpStatus?: string
  channel?: string
  lookup?: string
  pageSize?: number
}): Record<string, string> {
  const q: Record<string, string> = {}
  if (filter.appId?.trim()) {
    q.appId = filter.appId.trim()
  }
  if (filter.endpointId?.trim()) {
    q.endpointId = filter.endpointId.trim()
  }
  if (filter.outcome && filter.outcome !== 'all') {
    q.outcome = filter.outcome.trim()
  }
  if (filter.appKeyword?.trim()) {
    q.appKeyword = filter.appKeyword.trim()
  }
  if (filter.endpointKeyword?.trim()) {
    q.endpointKeyword = filter.endpointKeyword.trim()
  }
  if (filter.payloadKeyword?.trim()) {
    q.payloadKeyword = filter.payloadKeyword.trim()
  }
  if (filter.requestKeyword?.trim()) {
    q.requestKeyword = filter.requestKeyword.trim()
  }
  if (filter.responseKeyword?.trim()) {
    q.responseKeyword = filter.responseKeyword.trim()
  }
  if (filter.startTime?.trim()) {
    q.startTime = filter.startTime.trim()
  }
  if (filter.endTime?.trim()) {
    q.endTime = filter.endTime.trim()
  }
  if (filter.httpStatus?.trim()) {
    q.httpStatus = filter.httpStatus.trim()
  }
  if (filter.channel?.trim()) {
    q.channel = filter.channel.trim()
  }
  if (filter.lookup?.trim()) {
    q.lookup = filter.lookup.trim()
  }
  if (filter.page !== undefined && filter.page > 1) {
    q.page = String(filter.page)
  }
  if (filter.pageSize !== undefined && (filter.pageSize === 10 || filter.pageSize === 20 || filter.pageSize === 50) && filter.pageSize !== PAGE_SIZE) {
    q.pageSize = String(filter.pageSize)
  }
  return q
}

export interface RequestSequenceGuard {
  next(): number
  isLatest(seq: number): boolean
  current(): number
  invalidate(): void
}

/**
 * 异步请求序号防抖与覆盖保护：避免慢旧响应覆写快新响应。
 * 支持 invalidate() 显式废弃旧响应（如组件卸载或筛选切换）。
 */
export function createRequestSequenceGuard(): RequestSequenceGuard {
  let latestSequence = 0
  return {
    next() {
      latestSequence += 1
      return latestSequence
    },
    isLatest(seq: number) {
      return seq === latestSequence
    },
    current() {
      return latestSequence
    },
    invalidate() {
      latestSequence += 1
    },
  }
}

export interface PaginationResult {
  totalPages: number
  hasPrev: boolean
  hasNext: boolean
  offset: number
}

/**
 * 分页基础推算：总页数、上一页/下一页可用性、对应 offset。
 */
export function computePagination(opts: { total: number; limit: number; page: number }): PaginationResult {
  const limit = Math.max(1, opts.limit || PAGE_SIZE)
  const total = Math.max(0, opts.total || 0)
  const totalPages = Math.max(1, Math.ceil(total / limit))
  const page = Math.min(totalPages, Math.max(1, opts.page || 1))
  const offset = (page - 1) * limit
  return {
    totalPages,
    hasPrev: page > 1,
    hasNext: page < totalPages,
    offset,
  }
}

export interface PageBoundCheck {
  validPage: number
  isOutOfRange: boolean
}

/**
 * 数据返回后校正越界页码：
 * 若当前页超出实际最大页数（如 ?page=999 而 total=1），规范化为有效最大页并提示需要校正。
 */
export function normalizePageBound(currentPage: number, total: number, limit: number = PAGE_SIZE): PageBoundCheck {
  const pageSize = Math.max(1, limit)
  const totalCount = Math.max(0, total)
  const totalPages = Math.max(1, Math.ceil(totalCount / pageSize))

  if (totalCount > 0 && currentPage > totalPages) {
    return { validPage: totalPages, isOutOfRange: true }
  }
  if (totalCount === 0 && currentPage > 1) {
    return { validPage: 1, isOutOfRange: true }
  }
  return { validPage: Math.max(1, currentPage), isOutOfRange: false }
}

export interface AppOptionItem {
  id: string
  name: string
  code?: string
  isHistorical: boolean
  label: string
}

export interface EndpointOptionItem {
  id: string
  name: string
  method?: string
  path?: string
  isHistorical: boolean
  label: string
}

/**
 * 为应用选择下拉框派生选项，自动为深链选中的已删除/历史应用补充兜底选项，
 * 优先使用当前日志数据中存储的名称与代号，防止下拉框空白。
 */
export function deriveAppOptions(
  apps: App[],
  selectedId: string,
  logItems: NormalizedEndpointCall[] = [],
): AppOptionItem[] {
  const result: AppOptionItem[] = apps.map((a) => ({
    id: a.id,
    name: a.name,
    code: a.code,
    isHistorical: false,
    label: `${a.name} (${a.code})`,
  }))

  const trimmedSelected = (selectedId || '').trim()
  if (trimmedSelected && !result.some((item) => item.id === trimmedSelected)) {
    const matched = logItems.find((it) => it.appId === trimmedSelected)
    const name = matched?.appName || matched?.appCode || trimmedSelected
    const label =
      matched?.appCode && matched.appName
        ? `${matched.appName} (${matched.appCode}) [当前筛选]`
        : `${name} [当前筛选]`

    result.push({
      id: trimmedSelected,
      name,
      code: matched?.appCode,
      isHistorical: true,
      label,
    })
  }

  return result
}

/**
 * 为接口选择下拉框派生选项，自动为深链选中的已删除/历史接口补充兜底选项，
 * 优先使用当前日志数据中存储的名称、方法与路径，防止下拉框空白。
 */
export function deriveEndpointOptions(
  endpoints: EndpointSummary[],
  selectedId: string,
  logItems: NormalizedEndpointCall[] = [],
): EndpointOptionItem[] {
  const result: EndpointOptionItem[] = endpoints.map((ep) => ({
    id: ep.id,
    name: ep.name,
    method: ep.method,
    path: ep.path,
    isHistorical: false,
    label: `${ep.name} (${ep.method} ${ep.path})`,
  }))

  const trimmedSelected = (selectedId || '').trim()
  if (trimmedSelected && !result.some((item) => item.id === trimmedSelected)) {
    const matched = logItems.find((it) => it.endpointId === trimmedSelected)
    let label = `${trimmedSelected} [当前筛选]`
    let name = trimmedSelected
    let method: string | undefined
    let path: string | undefined

    if (matched) {
      name = matched.endpointName || trimmedSelected
      method = matched.method
      path = matched.path
      label = method && path ? `${name} (${method} ${path}) [当前筛选]` : `${name} [当前筛选]`
    }

    result.push({
      id: trimmedSelected,
      name,
      method,
      path,
      isHistorical: true,
      label,
    })
  }

  return result
}
