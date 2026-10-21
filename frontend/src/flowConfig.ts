import type { WorkflowConfig, WorkflowStep } from './types'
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
/** Includes all invocation inputs, so changing headers expires the visible test result. */
export function requestInputStamp(body: unknown, headers?: Record<string, unknown>, query?: Record<string, unknown>): string {
  let parsed = body
  if (typeof body === 'string') { try { parsed = JSON.parse(body.trim() || '{}') } catch { return body + JSON.stringify([headers??{},query??{}]) } }
  return JSON.stringify({body:parsed,headers:headers??{},query:query??{}})
}
