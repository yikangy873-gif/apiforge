import type { ParamRow, ScriptTestResult, FlowFields, PathMode, HttpMethod, EndpointTransport } from './types'
import { extractPlaceholderName, invokeRequestPath, readResultCodes, responseTemplateError } from './open/call'
import { effectiveRequestPath } from './endpointRoute'

export interface PublishedContract extends FlowFields {
  revisionId: string
  revisionNumber?: number | null
  method: HttpMethod
  path: string
  pathMode?: PathMode
  successHttpStatus?: number
  transport?: EndpointTransport
  requestPath?: string
  contentType: string
  jsonExample: string
  params: ParamRow[]
  responseEncoding?: 'legacy' | 'structured'
  responseShape?: 'rows' | 'array' | 'object'
  responseTemplate?: string
  responseScript?: string
  successCode?: string
  successMessage?: string
  failureCode?: string
  failureMessage?: string
}

/** A refreshed publication may carry a new app code before local app metadata refreshes. */
export function publishedRequestPath(appCode: string, contract: PublishedContract, address?: string): string {
  if (address) return invokeRequestPath(address)
  return contract.requestPath ?? effectiveRequestPath(appCode, contract)
}

export function usableResponsePreview(result: ScriptTestResult | null, context: { historical: boolean; draft: boolean; revisionId: string | null | undefined }): { status: number; body: unknown } | null {
  if (context.historical || context.draft || !context.revisionId?.trim() || !result || result.unreachable
    || result.outcome !== 'passed' || result.revisionId !== context.revisionId
    || !result.responsePreview || result.responsePreview.omitted) return null
  return { status: result.responsePreview.status, body: result.responsePreview.body }
}

import { readPathValue, setPathValue, buildExamplePayload } from './json/requestPath'

/** Sample values come from this immutable publication, never from the working draft or defaults. */
export function contractPayload(contract: PublishedContract): Record<string, unknown> {
  let sample: Record<string, unknown> = {}
  try {
    const parsed: unknown = JSON.parse(contract.jsonExample || '{}')
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) sample = JSON.parse(JSON.stringify(parsed))
  } catch { /* An unavailable example leaves its explicitly documented parameter samples. */ }
  const { payload } = buildExamplePayload(contract.params, sample)
  return payload
}

export function samplePathConflicts(contract: PublishedContract): string[] {
  let sample: Record<string, unknown> = {}
  try {
    const parsed: unknown = JSON.parse(contract.jsonExample || '{}')
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) sample = JSON.parse(JSON.stringify(parsed))
  } catch {
    return []
  }
  const conflicts: string[] = []
  const conflictedParamNames = new Set<string>()

  for (const p of contract.params) {
    if (!p.requestPath) continue
    const lookup = readPathValue(sample, p.requestPath, p.name)
    if (lookup.structureError) {
      conflictedParamNames.add(p.name)
      conflicts.push(`参数 ${p.name} 的请求路径 ${p.requestPath} 与报文示例结构冲突：${lookup.structureError}`)
    }
  }

  const result = buildExamplePayload(contract.params, sample)
  for (const c of result.conflicts) {
    const matchedParam = contract.params.find(p => c.includes(`参数 ${p.name}`))
    if (matchedParam && conflictedParamNames.has(matchedParam.name)) {
      continue
    }
    if (!conflicts.includes(c)) {
      conflicts.push(c)
    }
  }
  return conflicts
}



/** HTTP-shaped documentation, using the authoritative published method/path. */
export function requestExample(contract: PublishedContract): string {
  const payload = contractPayload(contract)
  const requestPath = contract.requestPath ?? contract.path
  if (contract.method === 'GET') {
    const query = new URLSearchParams()
    for (const [name, value] of Object.entries(payload)) {
      if (value === null || value === undefined) continue
      query.set(name, typeof value === 'object' ? JSON.stringify(value) : String(value))
    }
    const encoded = query.toString()
    const path = requestPath + (encoded ? (requestPath.includes('?') ? '&' : '?') + encoded : '')
    return `GET ${path}`
  }
  const method = contract.method || 'POST'
  return `${method} ${requestPath}\nContent-Type: ${contract.contentType}\n\n${JSON.stringify(payload, null, 2)}`
}

/** Copyable shell command for the selected snapshot; quote JSON and URLs literally. */
export function requestCurl(contract: PublishedContract, origin = ''): string {
  const quote = (text: string) => "'" + text.replace(/'/g, "'\\''") + "'"
  const firstLine = requestExample(contract).split('\n')[0]
  const path = firstLine.slice(contract.method.length + 1)
  const url = origin.replace(/\/$/, '') + path
  const method = contract.method || 'POST'
  if (method === 'GET') return `curl ${quote(url)}`
  const payload = contractPayload(contract)
  const formattedJson = JSON.stringify(payload, null, 2)
  return `curl -X ${method} ${quote(url)} \\
  -H ${quote('Content-Type: ' + contract.contentType)} \\
  --data-raw ${quote(formattedJson)}`
}

/** Mirrors ResponseRenderer shape/template rules with clearly marked symbolic row values. */
export function responseStructureExample(contract: PublishedContract): string {
  if (contract.mode === 'workflow') return '流程响应映射（ref 为数据路径；实际响应见测试预览）\n' + JSON.stringify(contract.responseMapping ?? {}, null, 2)
  if (contract.responseScript && contract.responseScript.trim()) {
    return `// Groovy 响应转换脚本（直接返回脚本 return 结果；编码 structured）\n${contract.responseScript}`
  }
  const row = { '<列名>': '<值；类型以实际执行结果为准>' }
  const shape = contract.responseShape ?? 'rows'
  let body: unknown = shape === 'object' ? row : shape === 'array' ? [row] : { rows: [row] }
  const template = contract.responseTemplate ?? ''
  if (template.trim()) {
    const name = extractPlaceholderName(template)
    if (!name || responseTemplateError(template)) return '无法生成结构示例：已发布响应外壳的占位符格式无效。'
    try {
      body = JSON.parse(template.replace(`{{${name}}}`, () => JSON.stringify(body)))
    } catch { return '无法生成结构示例：已发布响应外壳不是合法 JSON。' }
    if (body && typeof body === 'object' && !Array.isArray(body)) {
      const result = body as Record<string, unknown>
      const codes = readResultCodes(contract)
      if (Object.hasOwn(result, 'code')) result.code = codes.successCode
      if (Object.hasOwn(result, 'message')) result.message = codes.successMessage
    }
  }
  const empty = shape === 'object' ? '无行时为 null' : '无行时数组为空'
  return `结构示例，非实际响应；<…> 为占位符；${empty}；编码 ${contract.responseEncoding ?? 'legacy'}\n${JSON.stringify(body, null, 2)}`
}
