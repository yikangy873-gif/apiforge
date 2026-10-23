/**
 * 发布后的调用地址。页面自己用应用 code 和接口 path 拼，
 * 不写死某一个应用。后端若已经给出调用地址，用后端的。
 * 没有该字段时不报错。不把发布状态写进 localStorage。
 */
import type { ResponseShape, CallLogPersistence, CallLogsRange } from '../types'
import { effectiveRequestPath, type PathMode } from '../endpointRoute'
import { validRevisionNumber } from '../revisionNumber'

/** Display the actual transport result, including every successful 2xx. */
export function isSuccessHttpStatus(status: number): boolean {
  return status >= 200 && status < 300
}

export const DEFAULT_INVOKE_BODY = '{}'

export const RESPONSE_SHAPE_OPTIONS: { value: ResponseShape; label: string }[] = [
  { value: 'rows', label: '包在 rows 里' },
  { value: 'array', label: '直接返回数组' },
  { value: 'object', label: '直接返回第一条' },
]

/** 占位符名字：字母或下划线开头，后面只含字母、数字、下划线。不写死 data。 */
const PLACEHOLDER_NAME = /^[A-Za-z_][A-Za-z0-9_]*$/

/** 详情里没有 responseTemplate，或不是字符串时，返回 null。不要补成示例外壳。 */
export function readResponseTemplate(data: unknown): string | null {
  if (!data || typeof data !== 'object') return null
  if (!Object.prototype.hasOwnProperty.call(data, 'responseTemplate')) return null
  const value = (data as { responseTemplate?: unknown }).responseTemplate
  return typeof value === 'string' ? value : null
}

/** 空白算空，保存时交空字符串，让后端回到 responseShape。非空则原样交。 */
export function responseTemplateForSave(raw: string): string {
  return raw.trim() ? raw : ''
}

export const DEFAULT_RESULT_CODES = {
  successCode: '0000',
  successMessage: '成功',
  failureCode: '9999',
  failureMessage: '失败',
} as const

export interface ResultCodes {
  successCode: string
  successMessage: string
  failureCode: string
  failureMessage: string
}

function storedCode(data: object, key: keyof ResultCodes): string {
  if (!Object.prototype.hasOwnProperty.call(data, key)) return DEFAULT_RESULT_CODES[key]
  const value = (data as Record<string, unknown>)[key]
  if (typeof value !== 'string' || !value.trim()) return DEFAULT_RESULT_CODES[key]
  return value
}

/** 详情里没有或是空白时用默认，打开页就显示这四个值。 */
export function readResultCodes(data: unknown): ResultCodes {
  if (!data || typeof data !== 'object') return { ...DEFAULT_RESULT_CODES }
  return {
    successCode: storedCode(data, 'successCode'),
    successMessage: storedCode(data, 'successMessage'),
    failureCode: storedCode(data, 'failureCode'),
    failureMessage: storedCode(data, 'failureMessage'),
  }
}

/** 空白不原样交上去，改成交默认，避免存成空串。 */
export function resultCodesForSave(codes: ResultCodes): ResultCodes {
  return readResultCodes(codes)
}

/**
 * 空外壳合法，仍走 responseShape。
 * 非空时整段恰好一处 {{名字}}。名字以字母或下划线开头，后面只含字母、数字、下划线。
 * 先按 JSON 字符串规则跳过双引号（反斜杠转义），这一处不能出现在引号里。
 * 不合法时返回页面要展示的原因；合法返回 null。不发请求。
 */
export function responseTemplateError(raw: string): string | null {
  if (!raw.trim()) return null
  const hits = placeholderHits(raw)
  const invalid = hits.filter((hit) => !hit.valid)
  if (invalid.length > 0) {
    const shown = invalid[0].name === '' ? '{{}}' : `{{${invalid[0].name}}}`
    return `返回外壳里的 ${shown} 名字不合法。恰好一处 {{名字}}，名字以字母或下划线开头，后面只含字母、数字、下划线，例如 {{data}}、{{dataObj}}。`
  }
  if (hits.length === 0) {
    return '返回外壳里要有且只有一处 {{名字}}，名字以字母或下划线开头，例如 {{data}}、{{dataObj}}。'
  }
  if (hits.length > 1) {
    return `返回外壳里只能有一处 {{名字}}，现在有 ${hits.length} 处。`
  }
  if (hits[0].inString) {
    return `{{${hits[0].name}}} 不能写在引号里面的字符串中。`
  }
  return null
}

type PlaceholderHit = { name: string; inString: boolean; valid: boolean }

/** 引号里的也记下来，用来拒绝。名字不合法的 {{...}} 单独记，不当成合法占位符。 */
function placeholderHits(raw: string): PlaceholderHit[] {
  const hits: PlaceholderHit[] = []
  let inString = false
  let escaped = false
  for (let i = 0; i < raw.length; i++) {
    const ch = raw[i]
    if (inString) {
      if (escaped) {
        escaped = false
        continue
      }
      if (ch === '\\') {
        escaped = true
        continue
      }
      if (ch === '"') {
        inString = false
        continue
      }
    } else if (ch === '"') {
      inString = true
      continue
    }
    const found = readPlaceholder(raw, i)
    if (!found) continue
    hits.push({ name: found.name, inString, valid: found.valid })
    i += found.length - 1
  }
  return hits
}

/** {{ 到紧接着的 }}。中间出现引号就不算这一处占位符，避免把 {{"..."}} 整段当成名字。 */
function readPlaceholder(raw: string, start: number): { name: string; valid: boolean; length: number } | null {
  if (raw[start] !== '{' || raw[start + 1] !== '{') return null
  let end = start + 2
  while (end < raw.length && raw[end] !== '}' && raw[end] !== '"') end++
  if (end + 1 >= raw.length || raw[end] !== '}' || raw[end + 1] !== '}') return null
  const name = raw.slice(start + 2, end)
  return { name, valid: PLACEHOLDER_NAME.test(name), length: end + 2 - start }
}

/** 详情里没有 responseShape，或不是这三个值时，返回 null。不要改成默认 rows 假装已保存。 */
export function readResponseShape(data: unknown): ResponseShape | null {
  if (!data || typeof data !== 'object') return null
  const value = (data as { responseShape?: unknown }).responseShape
  if (value === 'rows' || value === 'array' || value === 'object') return value
  return null
}

/**
 * 响应正文本身。合法 JSON 只做缩进，不改结构。
 * 不能从表格反推，也不能把 {"rows":[...]} 拆成第一条。
 */
export function formatResponseBody(text: string): string {
  if (!text.trim()) return text
  try {
    return JSON.stringify(JSON.parse(text) as unknown, null, 2)
  } catch {
    return text
  }
}

export type ResultPayloadDisplay = {
  /** 优先信封（含 data）或完整 JSON 文本 */
  json: string
  /** 已拿到 data 字段（含 null） */
  hasData: boolean
  /** 尚无 data，提示等待后端补齐行数据 */
  waitingData: boolean
}

/**
 * 结果区展示：优先 code/message/data 信封；
 * 若暂无 data，展示完整 JSON，并标记 waitingData（文案由页面提示）。
 * 不伪造行数据，不改后端契约。
 */
export function formatResultPayloadDisplay(
  source: unknown,
  options?: { dataKey?: string },
): ResultPayloadDisplay {
  const dataKey = options?.dataKey?.trim() || 'data'
  const pretty = (value: unknown): string => {
    try {
      return JSON.stringify(value, null, 2)
    } catch {
      return String(value)
    }
  }

  if (source && typeof source === 'object' && !Array.isArray(source)) {
    const record = source as Record<string, unknown>
    // 若挂了 raw，优先从 raw 判断 data（测试结果）
    const probe =
      record.raw && typeof record.raw === 'object' && !Array.isArray(record.raw)
        ? (record.raw as Record<string, unknown>)
        : record

    if (Object.prototype.hasOwnProperty.call(probe, dataKey)) {
      const envelope: Record<string, unknown> = {}
      if (Object.prototype.hasOwnProperty.call(probe, 'code')) envelope.code = probe.code
      else if (Object.prototype.hasOwnProperty.call(record, 'code')) envelope.code = record.code
      if (Object.prototype.hasOwnProperty.call(probe, 'message')) envelope.message = probe.message
      else if (typeof record.message === 'string') envelope.message = record.message
      envelope[dataKey] = probe[dataKey]
      return { json: pretty(envelope), hasData: true, waitingData: false }
    }

    // 测试结果：自身带 data
    if (Object.prototype.hasOwnProperty.call(record, dataKey)) {
      const envelope: Record<string, unknown> = {}
      if (Object.prototype.hasOwnProperty.call(record, 'code')) envelope.code = record.code
      if (Object.prototype.hasOwnProperty.call(record, 'message')) envelope.message = record.message
      envelope[dataKey] = record[dataKey]
      return { json: pretty(envelope), hasData: true, waitingData: false }
    }

    const full = record.raw !== undefined ? record.raw : source
    return { json: pretty(full), hasData: false, waitingData: true }
  }

  if (typeof source === 'string') {
    try {
      return formatResultPayloadDisplay(JSON.parse(source) as unknown, options)
    } catch {
      return { json: source, hasData: false, waitingData: true }
    }
  }

  return { json: pretty(source), hasData: false, waitingData: true }
}

const ADDRESS_KEYS = ['callUrl', 'url', 'invokeUrl', 'openUrl', 'callPath', 'openPath', 'invokePath', 'address'] as const

/** POST /api/open/{appCode}{path}。path 已以 / 开头就不再加斜杠。 */
export function openInvokePath(appCode: string, endpointPath: string): string {
  return effectiveRequestPath(appCode, { path: endpointPath })
}

export function readCallAddress(data: unknown): string | null {
  if (!data || typeof data !== 'object') return null
  const record = data as Record<string, unknown>
  for (const key of ADDRESS_KEYS) {
    const value = record[key]
    if (typeof value === 'string' && value.trim()) return value.trim()
  }
  return null
}

/**
 * 有后端 callUrl 就用它展示（含 method+完整 URL 时原样规范，不再剥成仅 pathname）。
 * 暂无 callUrl（Bay 未上线）时按 method + code + path 拼兜底。
 * 试调用实际请求仍用 invokeRequestPath 从展示串取 pathname。
 */
export function formatCallAddress(
  raw: string | null,
  appCode: string,
  endpointPath: string,
  httpMethod: string = 'POST',
  pathMode?: PathMode,
): string {
  const verb = (httpMethod || 'POST').toUpperCase()
  if (!raw) {
    return `${verb} ${effectiveRequestPath(appCode, { path: endpointPath, pathMode })}`
  }
  const text = raw.trim()
  const methoded = text.match(/^(GET|POST|PUT|PATCH|DELETE)\s+(\S+)/i)
  if (methoded) return `${methoded[1].toUpperCase()} ${methoded[2]}`
  if (text.startsWith('http://') || text.startsWith('https://') || text.startsWith('/')) {
    return `${verb} ${text}`
  }
  return `${verb} /${text}`
}

/**
 * 从 formatCallAddress 形式的字符串（METHOD URL 或 URL）中解析出绝对 http/https URL 的 origin。
 * 不是绝对 http(s) URL 时返回 null。
 */
export function callAddressOrigin(address: string | null | undefined): string | null {
  if (typeof address !== 'string' || !address.trim()) return null
  const text = address.trim().replace(/^[A-Za-z]+\s+/, '').trim()
  try {
    const url = new URL(text)
    if ((url.protocol === 'http:' || url.protocol === 'https:') && url.origin && url.origin !== 'null') {
      return url.origin
    }
    return null
  } catch {
    return null
  }
}

/** 编辑框指纹与已保存不同：可测草稿，但不能推进发布门禁。 */
export function isUnsavedDraft(formStamp: string, savedStamp: string): boolean {
  return formStamp !== savedStamp
}

/** 已保存版本的测试才记入发布相关状态；草稿测试只看结果。 */
export function shouldRecordSavedTest(formStamp: string, savedStamp: string): boolean {
  return Boolean(savedStamp) && formStamp === savedStamp
}

/**
 * 已发布且本次保存内容与已保存不同 → 保存前提示「草稿与线上分离」。
 * 阶段3+ 保存不再下线；勿再提示「会下线」。
 * 比较依据是 endpointStamp；不含外壳/结果码。
 */
export function needsSaveDraftNotice(
  isPublished: boolean,
  formStamp: string,
  savedStamp: string,
): boolean {
  return isPublished && formStamp !== savedStamp
}

/** @deprecated 使用 needsSaveDraftNotice；保留别名避免外部旧引用断裂。 */
export function needsSaveUnpublishConfirm(
  isPublished: boolean,
  formStamp: string,
  savedStamp: string,
): boolean {
  return needsSaveDraftNotice(isPublished, formStamp, savedStamp)
}

/** 保存草稿确认文案（阶段4：线上仍跑旧版）。 */
export const SAVE_DRAFT_NOTICE =
  '保存后线上仍继续跑当前已发布版本；新草稿需重新测试并通过后再发布。确定保存吗？'

/** @deprecated 使用 SAVE_DRAFT_NOTICE */
export const SAVE_UNPUBLISH_CONFIRM = SAVE_DRAFT_NOTICE

/**
 * 发布资格展示用：本地只判断「未保存」；是否可发以后端 blockReasons 为准。
 * revision 对齐：已测修订 === 当前草稿修订，且 testStatus=passed。
 */
export function revisionTestPassed(opts: {
  unsaved: boolean
  testStatus: string | null | undefined
  revisionId: string | null | undefined
  testedRevisionId: string | null | undefined
}): boolean {
  if (opts.unsaved) return false
  if (opts.testStatus !== 'passed') return false
  const rev = (opts.revisionId || '').trim()
  const tested = (opts.testedRevisionId || '').trim()
  if (!rev || !tested) return false
  return rev === tested
}

/** 乐观锁冲突时页面固定提示（与后端 message 前缀一致）。 */
export const VERSION_CONFLICT_MESSAGE = '配置已被他人更新，请刷新后重试'

/** 回退后引导：新草稿未测，线上不变。 */
export const ROLLBACK_DRAFT_NOTICE =
  '已回退为新草稿（未测）。线上已发布版本不变；请测试通过后再发布。'

/**
 * 是否为乐观锁冲突：HTTP 409 + VERSION_CONFLICT（或 field=rowVersion）。
 */
export function isVersionConflict(meta: {
  status?: number
  code?: string | null
  field?: string | null
}): boolean {
  if (meta.status !== 409) return false
  if ((meta.code || '').trim() === 'VERSION_CONFLICT') return true
  if ((meta.field || '').trim() === 'rowVersion') return true
  return false
}

/** 更新 PUT 体附带详情里的 rowVersion；无则不加字段。 */
export function withRowVersion<T extends object>(
  body: T,
  rowVersion: number | null | undefined,
): T & { rowVersion?: number } {
  if (typeof rowVersion === 'number' && Number.isFinite(rowVersion)) {
    return { ...body, rowVersion }
  }
  return { ...body }
}

/** 把后端 blockReasons 拼成可读多行；无则回退 message。 */
export function formatBlockReasons(
  reasons: { code?: string; message?: string }[] | null | undefined,
  fallbackMessage?: string,
): string[] {
  const lines: string[] = []
  if (Array.isArray(reasons)) {
    for (const row of reasons) {
      if (!row) continue
      const code = typeof row.code === 'string' ? row.code.trim() : ''
      const message = typeof row.message === 'string' ? row.message.trim() : ''
      if (code && message) lines.push(`${code}：${message}`)
      else if (message) lines.push(message)
      else if (code) lines.push(code)
    }
  }
  if (lines.length) return lines
  if (fallbackMessage && fallbackMessage.trim()) return [fallbackMessage.trim()]
  return ['发布被阻断，但后端未返回具体原因。']
}

/** 短展示修订 ID（前 8 位）。 */
export function shortId(id: string | null | undefined): string {
  const text = (id || '').trim()
  if (!text) return '—'
  return text.length <= 8 ? text : text.slice(0, 8)
}

/** 版本卡片可读标签：ISO 时间完整展示，UUID 等仍用 shortId，避免「2026-10-」截断。 */
export function revisionLabel(id: string | null | undefined): string {
  const text = (id || '').trim()
  if (!text) return '—'
  if (/^\d{4}-\d{2}-\d{2}/.test(text)) return text
  return shortId(text)
}


/** 复制文本到剪贴板；优先 clipboard API，失败用 textarea + execCommand。 */
export async function copyText(text: string): Promise<boolean> {
  const value = text.trim()
  if (!value) return false
  try {
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(value)
      return true
    }
  } catch {
    /* fall through */
  }
  try {
    if (typeof document === 'undefined') return false
    const ta = document.createElement('textarea')
    ta.value = value
    ta.setAttribute('readonly', '')
    ta.style.position = 'fixed'
    ta.style.left = '-9999px'
    document.body.appendChild(ta)
    ta.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(ta)
    return ok
  } catch {
    return false
  }
}

export function invokeRequestPath(label: string): string {
  const text = label.trim().replace(/^(GET|POST|PUT|PATCH|DELETE)\s+/i, '')
  if (text.startsWith('http://') || text.startsWith('https://')) {
    try {
      const url = new URL(text)
      return `${url.pathname}${url.search}`
    } catch {
      return text
    }
  }
  return text.startsWith('/') ? text : `/${text}`
}

/** 现有 publish：ok 为 true 且 blocked 为 false 才算发布成功。缺字段不当成成功。 */
export function publishAllowsInvoke(data: unknown): boolean {
  if (!data || typeof data !== 'object') return false
  const row = data as { ok?: unknown; blocked?: unknown }
  return row.ok === true && row.blocked === false
}

/**
 * 接口详情里后端给的已发布标记。测试通过不算已发布。
 * 看不出就不显示，调用方不能用本地存储补一个。
 */
export function detailPublished(data: unknown): boolean {
  if (!data || typeof data !== 'object') return false
  const record = data as Record<string, unknown>
  if (record.published === true || record.isPublished === true) return true
  if (record.publishStatus === 'published' || record.status === 'published') return true
  if (typeof record.publishedAt === 'string' && record.publishedAt.trim()) return true
  return readCallAddress(data) !== null
}

export function shouldShowInvoke(sessionPublished: boolean, detail: unknown): boolean {
  return sessionPublished || detailPublished(detail)
}

export type InvokeRowsView =
  | { kind: 'empty'; message?: string }
  | { kind: 'table'; columns: string[]; rows: Record<string, unknown>[]; message?: string }
  | { kind: 'error'; reason: string }

export type PresentInvokeOptions = {
  successCode?: string
  failureCode?: string
  dataKey?: string
}

/** 从合法外壳里取出唯一占位符名；空或不合法返回 null。 */
export function extractPlaceholderName(raw: string): string | null {
  if (!raw.trim() || responseTemplateError(raw)) return null
  const hits = placeholderHits(raw).filter((hit) => hit.valid && !hit.inString)
  return hits.length === 1 ? hits[0].name : null
}

function reasonText(data: unknown): string {
  if (!data || typeof data !== 'object') return ''
  const record = data as { reason?: unknown; message?: unknown }
  if (typeof record.reason === 'string' && record.reason.trim()) return record.reason.trim()
  if (typeof record.message === 'string' && record.message.trim()) return record.message.trim()
  return ''
}

function rowObjects(items: unknown[]): InvokeRowsView {
  if (items.length === 0) return { kind: 'empty' }
  const rows: Record<string, unknown>[] = []
  for (const row of items) {
    if (!row || typeof row !== 'object' || Array.isArray(row)) {
      return { kind: 'error', reason: '返回的行不是对象，没有可展示的列。' }
    }
    rows.push(row as Record<string, unknown>)
  }
  const columns: string[] = []
  for (const row of rows) {
    for (const key of Object.keys(row)) {
      if (!columns.includes(key)) columns.push(key)
    }
  }
  return { kind: 'table', columns, rows }
}

/**
 * 表格只反映响应里已经有的行。
 * 带 code 外壳时按成功码/失败码判断，成功用 message + data（或自定义占位字段）展示。
 * 没有外壳的老形态（rows / 数组 / 对象）照旧，不能只看有没有 message。
 * 没有行（空数组或 null）就是空，不补假数据。
 */
export function presentInvokeBody(data: unknown, options?: PresentInvokeOptions): InvokeRowsView {
  const successCode = options?.successCode ?? DEFAULT_RESULT_CODES.successCode
  const failureCode = options?.failureCode ?? DEFAULT_RESULT_CODES.failureCode
  const dataKey = options?.dataKey?.trim() || 'data'

  if (data === null) return { kind: 'empty' }
  if (Array.isArray(data)) return rowObjects(data)
  if (!data || typeof data !== 'object') {
    return { kind: 'error', reason: reasonText(data) || '后端没有返回 rows。' }
  }
  const record = data as Record<string, unknown>

  if (typeof record.code === 'string' || typeof record.code === 'number') {
    const code = String(record.code)
    const message = typeof record.message === 'string' ? record.message.trim() : ''
    if (code === successCode) {
      const payload = Object.prototype.hasOwnProperty.call(record, dataKey) ? record[dataKey] : null
      return withSuccessMessage(presentSuccessPayload(payload), message)
    }
    if (code === failureCode || message) {
      return { kind: 'error', reason: message || `请求失败（${code}）` }
    }
    return { kind: 'error', reason: `请求失败（${code}）` }
  }

  if (Array.isArray(record.rows)) return rowObjects(record.rows)
  const reason = reasonText(data)
  if (reason) return { kind: 'error', reason }
  const keys = Object.keys(record)
  if (keys.length === 0) return { kind: 'error', reason: '后端没有返回 rows。' }
  return { kind: 'table', columns: keys, rows: [record] }
}

/** 成功外壳里的 data：对象一行、数组多行、null 没有行。不再把 message 当成失败。 */
function presentSuccessPayload(payload: unknown): InvokeRowsView {
  if (payload === null || payload === undefined) return { kind: 'empty' }
  if (Array.isArray(payload)) return rowObjects(payload)
  if (!payload || typeof payload !== 'object') {
    return { kind: 'error', reason: '返回的行不是对象，没有可展示的列。' }
  }
  const record = payload as Record<string, unknown>
  if (Array.isArray(record.rows)) return rowObjects(record.rows)
  const keys = Object.keys(record)
  if (keys.length === 0) return { kind: 'empty' }
  return { kind: 'table', columns: keys, rows: [record] }
}

function withSuccessMessage(view: InvokeRowsView, message: string): InvokeRowsView {
  if (!message) return view
  if (view.kind === 'error') return view
  return { ...view, message }
}

export function invokeFailureReason(data: unknown, status: number): string {
  const reason = reasonText(data)
  if (reason) return reason
  if (status === 0) return '试调用没有连上后端。'
  return `请求失败（${status}）`
}

export function cellText(value: unknown): string {
  if (value === null || value === undefined) return ''
  if (typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') return String(value)
  return JSON.stringify(value)
}


/** 列表行是否已发布；缺字段当未发布，不报错。 */
export function summaryIsPublished(row: {
  published?: boolean
  publishedAt?: string | null
  isPublished?: boolean
  publishStatus?: string
  status?: string
} | Record<string, unknown>): boolean {
  const record = row as Record<string, unknown>
  if (record.published === true || record.isPublished === true) return true
  if (record.publishStatus === 'published' || record.status === 'published') return true
  if (typeof record.publishedAt === 'string' && record.publishedAt.trim()) return true
  return false
}

/** 列表「返回格式」文案：单条/列表/rows，带外壳则标注；缺字段显示 —。 */
export function summaryResponseFormatLabel(row: {
  responseShape?: ResponseShape | string | null
  hasTemplate?: boolean
  responseTemplate?: string | null
}): string {
  const shape = row.responseShape
  let base = ''
  if (shape === 'object') base = '单条'
  else if (shape === 'array') base = '列表'
  else if (shape === 'rows') base = 'rows'
  else base = '—'
  const hasTpl =
    row.hasTemplate === true
    || (typeof row.responseTemplate === 'string' && row.responseTemplate.trim().length > 0)
  if (hasTpl && base !== '—') return `${base} · 带外壳`
  if (hasTpl && base === '—') return '带外壳'
  return base
}

function pickString(...vals: unknown[]): string {
  for (const v of vals) {
    if (typeof v === 'string' && v.trim()) return v.trim()
  }
  return ''
}

function pickNumber(...vals: unknown[]): number | null {
  for (const v of vals) {
    if (typeof v === 'number' && Number.isFinite(v)) return v
    if (typeof v === 'string' && v.trim() && Number.isFinite(Number(v))) return Number(v)
  }
  return null
}

export type CallOutcomeType = 'success' | 'failed' | 'unknown'

/**
 * 格式化调用时间展示（ISO 串截取为 YYYY-MM-DD HH:mm:ss）。
 */
export function formatAuditTime(timeStr: string | undefined | null): string {
  if (!timeStr || timeStr === '—') return '—'
  const m = String(timeStr).match(/^(\d{4}-\d{2}-\d{2})[T\s](\d{2}:\d{2}:\d{2})/)
  if (m) {
    return `${m[1]} ${m[2]}`
  }
  return String(timeStr)
}

/**
 * 格式化执行耗时：
 * 0 正常显示为 "0 ms"（不显示为破折号 —）；
 * 非空有限数值显示为 "X ms"；
 * null / undefined / 非数值显示为 "—"。
 */
export function formatDurationMs(durationMs: unknown): string {
  if (typeof durationMs === 'number' && Number.isFinite(durationMs)) {
    return `${durationMs} ms`
  }
  if (typeof durationMs === 'string' && durationMs.trim()) {
    const n = Number(durationMs.trim())
    if (Number.isFinite(n)) return `${n} ms`
  }
  return '—'
}

/**
 * 接口调用日志版本展示：
 * 遵循冻结契约第3条：页面版本优先 vN，无编号显示“历史版本”。
 */
export function callRevisionLabel(revisionNumber: unknown, _revisionId?: unknown): string {
  const n = validRevisionNumber(revisionNumber)
  if (n !== null) {
    return `v${n}`
  }
  return '历史版本'
}

/**
 * 判断调用记录的执行结果类别：
 * 支持中文（成功/失败/未知）与英文（success/failed/unknown/ok/error等），
 * 成功绿色、失败红色、unknown 中性色。
 */
export function callOutcome(call: unknown): CallOutcomeType {
  if (!call || typeof call !== 'object') return 'unknown'
  const r = call as Record<string, unknown>
  const raw = pickString(r.outcome, r.result).toLowerCase()
  if (raw === 'success' || raw === 'ok' || raw === 'passed' || raw === '成功') {
    return 'success'
  }
  if (raw === 'failed' || raw === 'failure' || raw === 'error' || raw === '失败') {
    return 'failed'
  }
  if (raw === 'unknown' || raw === '未知') {
    return 'unknown'
  }
  const httpStatus = pickNumber(r.httpStatus, r.status)
  if (httpStatus !== null) {
    if (httpStatus >= 200 && httpStatus < 300) return 'success'
    if (httpStatus >= 400) return 'failed'
  }
  return 'unknown'
}

export type NormalizedEndpointCall = {
  id: string
  requestId: string
  durable: boolean | null
  time: string
  method: string
  path: string
  clientAddress: string
  params: unknown
  responseBody: unknown
  result: string
  outcome: CallOutcomeType
  code: string
  httpStatus: number | null
  durationMs: number | null
  durationLabel: string
  rowOrAffectedCount: number | null
  failureReason: string
  failed: boolean
  appId: string
  appCode: string
  appName: string
  endpointId: string
  endpointName: string
  revisionId: string
  revisionNumber: number | null
  revisionLabel: string
  errorId: string
  source: string
  /** 原始调用时间（ISO），查询详情时回传 */
  at: string
  /** 日志库列表只含摘要，报文需调用详情接口读取 */
  payloadDeferred: boolean
  /** 报文超过 64 KB 时只给前 64 KB 文本 */
  requestPreview: string | null
  requestTruncated: boolean
  responsePreview: string | null
  responseTruncated: boolean
  requestBytes: number | null
  responseBytes: number | null
  channel: string
  clientIp: string
  peerAddress: string
  userAgent: string
  traceId: string
  transactionStatus: string
  errorCode: string
  mode: string
  returnedRows: number | null
  affectedRows: number | null
  serverInstance: string
  /** 幂等重放：带同一幂等键的重复请求直接返回了第一次的结果 */
  replayed: boolean
  /** 幂等键的 SHA-256，原始调用与重放据此对上 */
  idempotencyKeyHash: string
}

/** 把一条调用记录规范成展示用字段（兼容常见别名）。 */
export function normalizeEndpointCall(raw: unknown): NormalizedEndpointCall {
  const r = (raw && typeof raw === 'object' ? raw : {}) as Record<string, unknown>
  const id = pickString(r.id)
  const time = pickString(r.time, r.at, r.createdAt, r.calledAt, r.timestamp) || '—'
  const method = pickString(r.method) || '—'
  const path = pickString(r.path) || '—'
  const clientAddress = pickString(r.clientAddress, r.clientIp, r.remoteAddr, r.remoteAddress, r.ip) || '—'
  const params = Object.prototype.hasOwnProperty.call(r, 'params')
    ? r.params
    : Object.prototype.hasOwnProperty.call(r, 'requestParams')
      ? r.requestParams
      : Object.prototype.hasOwnProperty.call(r, 'requestBody')
        ? r.requestBody
        : undefined

  const responseBody = Object.prototype.hasOwnProperty.call(r, 'responseBody')
    ? r.responseBody
    : Object.prototype.hasOwnProperty.call(r, 'response')
      ? r.response
      : Object.prototype.hasOwnProperty.call(r, 'responsePayload')
        ? r.responsePayload
        : undefined

  const outcome = callOutcome(r)
  let result = '—'
  if (outcome === 'success') result = '成功'
  else if (outcome === 'failed') result = '失败'
  else if (outcome === 'unknown') {
    const rawLower = pickString(r.result, r.outcome).toLowerCase()
    if (rawLower === 'unknown' || rawLower === '未知' || !rawLower) {
      result = '未知'
    } else {
      result = pickString(r.result, r.outcome)
    }
  }

  const codeRaw = r.resultCode !== undefined && r.resultCode !== null ? r.resultCode : r.code
  const code = codeRaw === null || codeRaw === undefined ? '—' : String(codeRaw)
  const httpStatus = pickNumber(r.httpStatus, r.status)
  const durationMs = pickNumber(r.durationMs, r.duration, r.elapsedMs)
  const durationLabel = formatDurationMs(durationMs)
  const rowOrAffectedCount = pickNumber(r.rowOrAffectedCount, r.rowCount, r.affectedRows, r.rows)
  const failureReason = pickString(r.errorMessage, r.failureReason, r.reason, r.message)
  const failed = outcome === 'failed'

  const appId = pickString(r.appId)
  const appCode = pickString(r.appCode)
  const appName = pickString(r.appName)
  const endpointId = pickString(r.endpointId)
  const endpointName = pickString(r.endpointName)
  const revisionId = pickString(r.revisionId)
  const revisionNumber = validRevisionNumber(r.revisionNumber)
  const revisionLabel = callRevisionLabel(r.revisionNumber, r.revisionId)
  const errorId = pickString(r.errorId)
  const source = pickString(r.source)

  return {
    id,
    requestId: pickString(r.requestId),
    durable: typeof r.durable === 'boolean' ? r.durable : null,
    time,
    method,
    path,
    clientAddress,
    params,
    responseBody,
    result,
    outcome,
    code,
    httpStatus,
    durationMs,
    durationLabel,
    rowOrAffectedCount,
    failureReason,
    failed,
    appId,
    appCode,
    appName,
    endpointId,
    endpointName,
    revisionId,
    revisionNumber,
    revisionLabel,
    errorId,
    source,
    at: pickString(r.at),
    payloadDeferred: r.payloadDeferred === true,
    requestPreview: typeof r.requestPreview === 'string' ? r.requestPreview : null,
    requestTruncated: r.requestTruncated === true,
    responsePreview: typeof r.responsePreview === 'string' ? r.responsePreview : null,
    responseTruncated: r.responseTruncated === true,
    requestBytes: pickNumber(r.requestBytes),
    responseBytes: pickNumber(r.responseBytes),
    channel: pickString(r.channel),
    clientIp: pickString(r.clientIp),
    peerAddress: pickString(r.peerAddress),
    userAgent: pickString(r.userAgent),
    traceId: pickString(r.traceId),
    transactionStatus: pickString(r.transactionStatus),
    errorCode: pickString(r.errorCode),
    mode: pickString(r.mode),
    returnedRows: pickNumber(r.returnedRows),
    affectedRows: pickNumber(r.affectedRows),
    serverInstance: pickString(r.serverInstance),
    replayed: r.replayed === true,
    idempotencyKeyHash: pickString(r.idempotencyKeyHash),
  }
}

export interface CallLogsResultPayload {
  items: NormalizedEndpointCall[]
  total: number
  limit: number
  offset: number
  totalCapped?: boolean
  nextBefore?: string | null
  range?: CallLogsRange
  persistence?: CallLogPersistence
}

export function normalizeCallLogPersistence(raw: unknown): CallLogPersistence | undefined {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return undefined
  const r = raw as Record<string, unknown>
  const count = (value: unknown) => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0 ? value : null
  const result: CallLogPersistence = {
    durable: typeof r.durable === 'boolean' ? r.durable : null,
    failureCount: count(r.failureCount),
    pendingCount: count(r.pendingCount),
    pendingLimit: count(r.pendingLimit),
    droppedCount: count(r.droppedCount),
    lastFailureAt: pickString(r.lastFailureAt) || null,
    lastFailureCode: pickString(r.lastFailureCode) || null,
  }
  if (typeof r.store === 'string' && r.store) result.store = r.store
  const db = r.database
  if (db && typeof db === 'object' && !Array.isArray(db)) {
    const d = db as Record<string, unknown>
    result.database = {
      ready: typeof d.ready === 'boolean' ? d.ready : null,
      lastError: pickString(d.lastError) || null,
      maintenanceError: pickString(d.maintenanceError) || null,
      unshippedBytes: count(d.unshippedBytes),
      lagMillis: count(d.lagMillis),
      droppedCount: count(d.droppedCount),
      lastDroppedAt: pickString(d.lastDroppedAt) || null,
      full: typeof d.full === 'boolean' ? d.full : null,
      onBufferFull: pickString(d.onBufferFull) || null,
    }
  }
  return result
}

/** 规范化全局调用日志列表响应 */
export function normalizeCallLogsResult(data: unknown): CallLogsResultPayload {
  if (!data || typeof data !== 'object') {
    return { items: [], total: 0, limit: 50, offset: 0 }
  }
  const r = data as Record<string, unknown>
  const rawItems = Array.isArray(r.items) ? r.items : Array.isArray(r.calls) ? r.calls : []
  const items = rawItems.map(normalizeEndpointCall)
  const total = typeof r.total === 'number' && Number.isFinite(r.total) && r.total >= 0 ? r.total : items.length
  const limit = typeof r.limit === 'number' && Number.isFinite(r.limit) && r.limit > 0 ? r.limit : 50
  const offset = typeof r.offset === 'number' && Number.isFinite(r.offset) && r.offset >= 0 ? r.offset : 0
  const persistence = normalizeCallLogPersistence(r.persistence)
  const result: CallLogsResultPayload = { items, total, limit, offset, ...(persistence ? { persistence } : {}) }
  if (r.totalCapped === true) result.totalCapped = true
  if (typeof r.nextBefore === 'string' && r.nextBefore) result.nextBefore = r.nextBefore
  const range = r.range
  if (range && typeof range === 'object' && !Array.isArray(range)) {
    const g = range as Record<string, unknown>
    if (typeof g.start === 'string' && typeof g.end === 'string') {
      result.range = { start: g.start, end: g.end, defaulted: g.defaulted === true }
    }
  }
  return result
}

/** 从调用记录列表响应里抽出数组；支持 items/calls/data/rows 或裸数组。 */
export function extractEndpointCalls(data: unknown): unknown[] {
  if (Array.isArray(data)) return data
  if (!data || typeof data !== 'object') return []
  const record = data as Record<string, unknown>
  for (const key of ['calls', 'items', 'data', 'rows', 'records']) {
    const v = record[key]
    if (Array.isArray(v)) return v
  }
  return []
}
