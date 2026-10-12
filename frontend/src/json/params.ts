import type { ParamRow, ParamType } from '../types'

export interface ExampleParse {
  error: string
  nestedKeys: string[]
  params: ParamRow[]
}

const TYPE_LABEL: Record<ParamType, string> = {
  integer: '整数',
  number: '小数',
  string: '文本',
  boolean: '布尔',
  null: '空',
  array: '数组',
  json: 'JSON',
  jsonb: 'JSONB',
}

export function paramTypeLabel(type: ParamType): string {
  return TYPE_LABEL[type]
}

export function inferType(value: unknown): ParamType {
  if (value === null) return 'null'
  if (typeof value === 'boolean') return 'boolean'
  if (typeof value === 'string') return 'string'
  if (typeof value === 'number') return Number.isInteger(value) ? 'integer' : 'number'
  if (Array.isArray(value) && value.length && inferArrayItemType(value)) return 'array'
  if (typeof value === 'object') return 'jsonb'
  return 'string'
}

function inferArrayItemType(value: unknown[]): ParamRow['itemType'] {
  if (value.every(v => typeof v === 'number' && Number.isInteger(v))) return 'integer'
  if (value.every(v => typeof v === 'number')) return 'number'
  if (value.every(v => typeof v === 'boolean')) return 'boolean'
  if (value.every(v => typeof v === 'string')) return 'string'
  return undefined
}

/** 空白 JSON 不生成参数。格式错误时说明无法按 JSON 解析。只把最外层字段作为请求参数，嵌套值使用 JSONB。 */
export function parseExample(text: string): ExampleParse {
  if (!text.trim()) return { error: '', nestedKeys: [], params: [] }
  let value: unknown
  try {
    value = JSON.parse(text)
  } catch (err) {
    const detail = err instanceof Error ? err.message : '无法解析'
    return { error: `无法按 JSON 解析：${detail}`, nestedKeys: [], params: [] }
  }
  if (value === null || typeof value !== 'object' || Array.isArray(value)) {
    return {
      error: '无法按 JSON 对象解析。最外层须为对象。',
      nestedKeys: [],
      params: [],
    }
  }
  const nestedKeys: string[] = []
  const params: ParamRow[] = []
  for (const [key, field] of Object.entries(value as Record<string, unknown>)) {
    params.push({
      sourceKey: key,
      name: key,
      type: inferType(field),
      ...(inferType(field) === 'array' ? { itemType: inferArrayItemType(field as unknown[]) } : {}),
      required: field !== null,
    })
  }
  return { error: '', nestedKeys, params }
}

/** Explicit additive import. The request name is identity; sourceKey is provenance only. */
export function mergeParams(prev: ParamRow[], inferred: ParamRow[]): ParamRow[] {
  const result = prev.map(row => ({ ...row }))
  for (const next of inferred) {
    const index = result.findIndex(row => row.name === next.name)
    if (index < 0) result.push({ ...next })
    else if (result[index].typeConfirmed === false && next.typeConfirmed !== false) {
      result[index] = { ...result[index], type: next.type, typeConfirmed: true, ...(next.itemType ? { itemType: next.itemType } : {}) }
    }
  }
  return result
}

export function validatePayload(raw: string, params: ParamRow[], method: 'GET' | 'POST' = 'POST'): string[] {
  if (!raw.trim()) {
    return params.filter((p) => p.required).map((p) => `缺少必填字段 ${p.name}`)
  }
  let value: unknown
  try {
    value = JSON.parse(raw)
  } catch (err) {
    const detail = err instanceof Error ? err.message : '无法解析'
    return [`无法按 JSON 解析：${detail}`]
  }
  if (value === null || typeof value !== 'object' || Array.isArray(value)) {
    return ['无法按 JSON 对象解析。本期只支持最外层为对象。']
  }
  const body = value as Record<string, unknown>
  const errors: string[] = method === 'GET' ? queryPayloadErrors(body) : []
  for (const param of params) {
    if (!Object.prototype.hasOwnProperty.call(body, param.name)) {
      if (param.required) errors.push(`缺少必填字段 ${param.name}`)
      continue
    }
    const field = body[param.name]
    if (field === null) {
      if (method !== 'GET' && !(param.nullable ?? !param.required)) errors.push(`字段 ${param.name} 不能为空`)
      continue
    }
    if (!valueMatches(field, param.type, param.itemType)) {
      errors.push(`字段 ${param.name} 应为${TYPE_LABEL[param.type]}`)
    }
  }
  return errors
}

function valueMatches(value: unknown, type: ParamType, itemType?: ParamRow['itemType']): boolean {
  if (type === 'array') return Array.isArray(value) && !!itemType && value.every(v => v !== null && valueMatches(v, itemType))
  if (type === 'json' || type === 'jsonb') return value !== null && typeof value === 'object'
  if (type === 'integer') return typeof value === 'number' && Number.isInteger(value)
  if (type === 'number') return typeof value === 'number'
  if (type === 'string') return typeof value === 'string'
  if (type === 'boolean') return typeof value === 'boolean'
  if (type === 'null') return value === null
  return false
}

export function paramNameError(params: ParamRow[]): string[] {
  const errors: string[] = []
  const seen = new Set<string>()
  for (const param of params) {
    if (!/^[A-Za-z_][A-Za-z0-9_]{0,62}$/.test(param.name)) {
      errors.push(`参数名 ${param.name || '（空）'} 须以字母或下划线开头，仅含字母、数字、下划线，最多 63 字符`)
    }
    const key = param.name.toLowerCase()
    if (seen.has(key)) errors.push(`参数名重复：${param.name}`)
    seen.add(key)
  }
  return errors
}

/** Same contract checks as the server, including backwards-compatible nullable. */
export function paramContractErrors(params: ParamRow[], method: 'GET' | 'POST'): string[] {
  const errors: string[] = []
  for (const p of params) {
    const nullable = p.nullable ?? !p.required
    if (p.required && p.hasDefault) errors.push(`${p.name}：必填参数不能同时设置默认值`)
    if (!p.required && !nullable && !p.hasDefault) errors.push(`${p.name}：可选且不可空时需要默认值`)
    if (p.type === 'array' && !p.itemType) errors.push(`${p.name}：选择数组元素类型`)
    if (method === 'GET' && ['array', 'json', 'jsonb'].includes(p.type)) errors.push(`${p.name}：数组和 JSON 参数仅支持 POST`)
    if (p.hasDefault && (p.defaultValue === undefined || (p.defaultValue === null ? !nullable : !valueMatches(p.defaultValue, p.type, p.itemType)))) errors.push(`${p.name}：默认值与类型或可空设置不符`)
  }
  return errors
}

/** URL query values have no null representation. */
export function queryPayloadErrors(payload: unknown): string[] {
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) return ['GET 查询参数须为 JSON 对象']
  return Object.entries(payload).filter(([, value]) => value === null).map(([name]) => `GET 查询参数 ${name} 无法表达 null，请省略该字段或使用 POST`)
}

export interface ParamImportPreview {
  name: string
  incoming: ParamRow
  existing?: ParamRow
  status: 'new' | 'retained' | 'conflict'
}
/** Compare the incoming evidence without changing the existing contract. */
export function paramImportPreview(existing: ParamRow[], incoming: ParamRow[]): ParamImportPreview[] {
  return incoming.map(row => {
    const previous = existing.find(p => p.name === row.name)
    const conflict = previous && previous.typeConfirmed !== false && (previous.type !== row.type || (row.type === 'array' && previous.itemType !== row.itemType))
    return { name: row.name, incoming: row, existing: previous, status: !previous ? 'new' : conflict ? 'conflict' : 'retained' }
  })
}

/** Each rule belongs to its parameter row, including both sides of a duplicate. */
export function parameterIssues(params: ParamRow[], method: 'GET' | 'POST'): string[][] {
  const counts = new Map<string, number>()
  for (const p of params) counts.set(p.name.toLowerCase(), (counts.get(p.name.toLowerCase()) ?? 0) + 1)
  return params.map(p => {
    const issues = [...paramNameError([p]), ...paramContractErrors([p], method)]
    if ((counts.get(p.name.toLowerCase()) ?? 0) > 1) issues.push(`参数名重复：${p.name}`)
    if (p.typeConfirmed === false) issues.push(`请选择 ${p.name} 的类型`)
    return issues
  })
}
