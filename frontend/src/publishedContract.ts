import type { ParamRow, ScriptTestResult, FlowFields } from './types'
import { extractPlaceholderName, readResultCodes, responseTemplateError } from './open/call'

export interface PublishedContract extends FlowFields {
  revisionId: string
  method: 'GET' | 'POST'
  path: string
  contentType: string
  jsonExample: string
  params: ParamRow[]
  responseEncoding?: 'legacy' | 'structured'
  responseShape?: 'rows' | 'array' | 'object'
  responseTemplate?: string
  successCode?: string
  successMessage?: string
  failureCode?: string
  failureMessage?: string
}

export function usableResponsePreview(result: ScriptTestResult | null, context: { historical: boolean; draft: boolean; revisionId: string | null | undefined }): { status: number; body: unknown } | null {
  if (context.historical || context.draft || !context.revisionId?.trim() || !result || result.unreachable
    || result.outcome !== 'passed' || result.revisionId !== context.revisionId
    || !result.responsePreview || result.responsePreview.omitted) return null
  return { status: result.responsePreview.status, body: result.responsePreview.body }
}

/** Sample values come from this immutable publication, never from the working draft or defaults. */
export function contractPayload(contract: PublishedContract): Record<string, unknown> {
  let sample: Record<string, unknown> = {}
  try {
    const parsed: unknown = JSON.parse(contract.jsonExample || '{}')
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) sample = parsed as Record<string, unknown>
  } catch { /* An unavailable example leaves its explicitly documented parameter samples. */ }
  for (const parameter of contract.params) {
    if (Object.hasOwn(sample, parameter.name) || parameter.exampleValue === undefined) continue
    if (parameter.exampleValue === null && !(parameter.nullable ?? !parameter.required)) continue
    // Defining an own property also handles a valid parameter named __proto__.
    Object.defineProperty(sample, parameter.name, {
      value: JSON.parse(JSON.stringify(parameter.exampleValue)), enumerable: true, writable: true, configurable: true,
    })
  }
  return sample
}

/** HTTP-shaped documentation, using the authoritative published method/path. */
export function requestExample(contract: PublishedContract): string {
  const payload = contractPayload(contract)
  if (contract.method === 'GET') {
    const query = new URLSearchParams()
    for (const [name, value] of Object.entries(payload)) {
      if (value === null || value === undefined) continue
      query.set(name, typeof value === 'object' ? JSON.stringify(value) : String(value))
    }
    const encoded = query.toString()
    const path = contract.path + (encoded ? (contract.path.includes('?') ? '&' : '?') + encoded : '')
    return `GET ${path}`
  }
  return `POST ${contract.path}\nContent-Type: ${contract.contentType}\n\n${JSON.stringify(payload, null, 2)}`
}

/** Mirrors ResponseRenderer shape/template rules with clearly marked symbolic row values. */
export function responseStructureExample(contract: PublishedContract): string {
  if (contract.mode === 'workflow') return '流程响应映射（ref 为数据路径；实际响应见测试预览）\n' + JSON.stringify(contract.responseMapping ?? {}, null, 2)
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
