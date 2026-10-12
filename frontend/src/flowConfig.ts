import type { EndpointInput, WorkflowConfig, WorkflowStep } from './types'
import { extractPlaceholderName } from './open/call'
export function moveStep(steps: WorkflowStep[], index: number, delta: number): WorkflowStep[] {
  const next = steps.slice(), target = index + delta
  if (target < 0 || target >= next.length) return next
  ;[next[index], next[target]] = [next[target]!, next[index]!]
  return next
}
export function flowErrors(flow?: WorkflowConfig): string[] {
  if (!flow?.steps?.length) return ['流程至少需要一个步骤']
  const errors: string[] = [], names = new Set<string>()
  if (flow.steps.length > 20) errors.push('流程最多 20 个步骤')
  for (const step of flow.steps) {
    if (!/^[A-Za-z_][A-Za-z0-9_]{0,62}$/.test(step.name)) errors.push(`步骤名称 ${step.name} 格式不正确`)
    if (names.has(step.name)) errors.push(`步骤名称 ${step.name} 重复`)
    names.add(step.name)
    if (step.type === 'sql' && !(step.sqlAssetCode ? step.sqlRevision : step.sql?.trim())) errors.push(`步骤 ${step.name} 需要 SQL 或固定的 SQL 版本`)
    if (step.type === 'assert' && !step.condition) errors.push(`断言 ${step.name} 需要条件`)
  }
  return errors
}
/** Keeps the original multi-statement script intact. Explicit user action makes a new workflow draft. */
export function convertScript(input: EndpointInput): EndpointInput {
  const result = JSON.parse(JSON.stringify(input)) as EndpointInput
  const data = { ref: '/steps/main/data' }
  let mapping: unknown = input.responseShape === 'rows' || !input.responseShape ? { rows: data } : data
  const template = input.responseTemplate?.trim()
  if (template) {
    const placeholder = extractPlaceholderName(template)
    if (!placeholder) throw new Error('请先修正响应外壳')
    const object = JSON.parse(template.replace(`{{${placeholder}}}`, () => JSON.stringify(mapping))) as Record<string, unknown>
    if (object && !Array.isArray(object)) {
      if (Object.hasOwn(object,'code')) object.code = { literal: input.successCode ?? '0000' }
      if (Object.hasOwn(object,'message')) object.message = { literal: input.successMessage ?? '成功' }
    }
    mapping = object
  }
  result.mode = 'workflow'
  result.workflow = { schemaVersion: 1, steps: [{ name: 'main', type: 'sql', sql: input.sql || 'SELECT 1 AS value', params: result.params,
    output: input.responseShape === 'object' ? 'one' : 'many', bindings: Object.fromEntries(result.params.map(p => [p.name, {ref:`/request/${input.method === 'GET' ? 'query' : 'body'}/${p.name.replace(/~/g,'~0').replace(/\//g,'~1')}`}])) }] }
  result.responseMapping = mapping
  return result
}

/** Includes all invocation inputs, so changing headers expires the visible test result. */
export function requestInputStamp(body: unknown, headers?: Record<string, unknown>, query?: Record<string, unknown>): string {
  let parsed = body
  if (typeof body === 'string') { try { parsed = JSON.parse(body.trim() || '{}') } catch { return body + JSON.stringify([headers??{},query??{}]) } }
  return JSON.stringify({body:parsed,headers:headers??{},query:query??{}})
}
