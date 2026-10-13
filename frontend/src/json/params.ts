import type { ParamRow, ParamType } from '../types'
import { readPathValue, validateRequestPath, extractNestedParamCandidates } from './requestPath'

export interface ExampleParse {
  error: string
  nestedKeys: string[]
  params: ParamRow[]
  expandedParams: ParamRow[]
  duplicateLeafNames: string[]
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

/** 空白 JSON 不生成参数。格式错误时说明无法按 JSON 解析。同时提供对象作为 JSONB 和展开字段路径两种候选。 */
export function parseExample(text: string): ExampleParse {
  if (!text.trim()) return { error: '', nestedKeys: [], params: [], expandedParams: [], duplicateLeafNames: [] }
  let value: unknown
  try {
    value = JSON.parse(text)
  } catch (err) {
    const detail = err instanceof Error ? err.message : '无法解析'
    return { error: `无法按 JSON 解析：${detail}`, nestedKeys: [], params: [], expandedParams: [], duplicateLeafNames: [] }
  }
  if (value === null || typeof value !== 'object' || Array.isArray(value)) {
    return {
      error: '无法按 JSON 对象解析。最外层须为对象。',
      nestedKeys: [],
      params: [],
      expandedParams: [],
      duplicateLeafNames: [],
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

  // 展开嵌套对象候选
  const candidates = extractNestedParamCandidates(value)
  const nameCounts = new Map<string, number>()
  for (const c of candidates) {
    const k = c.name.toLowerCase()
    nameCounts.set(k, (nameCounts.get(k) ?? 0) + 1)
  }
  const duplicateLeafNames = Array.from(nameCounts.entries())
    .filter(([, count]) => count > 1)
    .map(([name]) => name)

  const expandedParams: ParamRow[] = candidates.map(c => ({
    sourceKey: c.name,
    name: c.name,
    requestPath: c.requestPath,
    type: inferType(c.value),
    ...(inferType(c.value) === 'array' ? { itemType: inferArrayItemType(c.value as unknown[]) } : {}),
    required: c.value !== null,
    typeConfirmed: c.value !== null,
    exampleValue: c.value,
  }))

  return { error: '', nestedKeys, params, expandedParams, duplicateLeafNames }
}

/** Explicit additive import. The request name is identity; sourceKey is provenance only. */
export function mergeParams(prev: ParamRow[], inferred: ParamRow[]): ParamRow[] {
  const result = prev.map(row => ({ ...row }))
  for (const next of inferred) {
    const index = result.findIndex(row => row.name === next.name)
    if (index < 0) {
      result.push({ ...next })
    } else {
      if (next.requestPath !== undefined && next.requestPath !== null) {
        result[index].requestPath = next.requestPath
      }
      if (result[index].typeConfirmed === false && next.typeConfirmed !== false) {
        result[index] = { ...result[index], type: next.type, typeConfirmed: true, ...(next.itemType ? { itemType: next.itemType } : {}) }
      }
    }
  }
  return result
}

export function validatePayload(raw: string, params: ParamRow[], method: 'GET' | 'POST' = 'POST'): string[] {
  if (!raw.trim()) {
    return params.filter((p) => p.required).map((p) => {
      const pathDesc = p.requestPath ? `（路径 ${p.requestPath}）` : ''
      return `缺少必填字段 ${p.name}${pathDesc}`
    })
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
    const lookup = readPathValue(body, param.requestPath, param.name)
    if (lookup.structureError) {
      errors.push(`请求结构错误：${lookup.structureError}（参数 ${param.name}，路径 ${param.requestPath ?? param.name}）`)
      continue
    }
    if (!lookup.present) {
      if (param.required) {
        const pathDesc = param.requestPath ? `（路径 ${param.requestPath}）` : ''
        errors.push(`缺少必填字段 ${param.name}${pathDesc}`)
      }
      continue
    }
    const field = lookup.value
    if (field === null) {
      if (method !== 'GET' && !(param.nullable ?? !param.required)) {
        const pathDesc = param.requestPath ? `（路径 ${param.requestPath}）` : ''
        errors.push(`字段 ${param.name}${pathDesc} 不能为空`)
      }
      continue
    }
    if (!valueMatches(field, param.type, param.itemType)) {
      const pathDesc = param.requestPath ? `（路径 ${param.requestPath}）` : ''
      errors.push(`字段 ${param.name}${pathDesc} 应为${TYPE_LABEL[param.type]}`)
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
    const pathError = validateRequestPath(p.requestPath, method)
    if (pathError) errors.push(`${p.name}：${pathError}`)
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
  status: 'new' | 'retained' | 'conflict' | 'path_update' | 'duplicate_leaf'
}

export interface CandidateNameValidation {
  valid: boolean
  errors: string[]
  duplicateNames: string[]
}

/**
 * 校验候选参数自定义名称是否合法且唯一。
 */
export function validateCandidateNames(candidates: ParamRow[]): CandidateNameValidation {
  const errors: string[] = []
  const nameCounts = new Map<string, number>()

  for (const c of candidates) {
    const raw = (c.name ?? '').trim()
    if (!raw) {
      errors.push(`参数路径 ${c.requestPath || '未知'} 的 SQL 参数名不能为空`)
      continue
    }
    if (!/^[A-Za-z_][A-Za-z0-9_]{0,62}$/.test(raw)) {
      errors.push(`SQL 参数名 "${raw}" 不合法，仅支持字母、数字、下划线且不能以数字开头（1-63字符）`)
    }
    const lower = raw.toLowerCase()
    nameCounts.set(lower, (nameCounts.get(lower) ?? 0) + 1)
  }

  const duplicateNames = Array.from(nameCounts.entries())
    .filter(([, count]) => count > 1)
    .map(([name]) => name)

  if (duplicateNames.length > 0) {
    errors.push(`存在重复的 SQL 参数名：${duplicateNames.join('、')}，请为重名参数指定不同的 SQL 参数名`)
  }

  return {
    valid: errors.length === 0,
    errors,
    duplicateNames,
  }
}

export function candidateKey(param: ParamRow, index?: number): string {
  return param.requestPath || (index !== undefined ? `${index}:${param.name}` : param.name)
}

export function applyCandidateCustomNames(
  candidates: ParamRow[],
  customNames: Record<string, string>,
): ParamRow[] {
  return candidates.map((c, idx) => {
    const key = candidateKey(c, idx)
    const custom = customNames[key]
    if (custom !== undefined) {
      return { ...c, name: custom }
    }
    return c
  })
}

/** Compare the incoming evidence without changing the existing contract. */
export function paramImportPreview(
  existing: ParamRow[],
  incoming: ParamRow[],
  duplicateLeafNames: string[] = [],
): ParamImportPreview[] {
  const dupSet = new Set(duplicateLeafNames.map(n => n.toLowerCase()))
  return incoming.map(row => {
    const previous = existing.find(p => p.name === row.name)
    if (dupSet.has(row.name.toLowerCase())) {
      return { name: row.name, incoming: row, existing: previous, status: 'duplicate_leaf' }
    }
    const conflict = previous && previous.typeConfirmed !== false && (previous.type !== row.type || (row.type === 'array' && previous.itemType !== row.itemType))
    let status: ParamImportPreview['status'] = !previous ? 'new' : conflict ? 'conflict' : 'retained'
    if (previous && !conflict && row.requestPath && row.requestPath !== previous.requestPath) {
      status = 'path_update'
    }
    return { name: row.name, incoming: row, existing: previous, status }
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
