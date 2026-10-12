import type { Endpoint, EndpointInput, ParamRow, ScriptTestRequest } from './types'
import { mergeParams, parseExample } from './json/params'
import { scriptParams } from './sql/analyze'
export function reconcileSqlParams(params: ParamRow[], sql: string, previousSql?: string, protectedNames: Iterable<string> = []): ParamRow[] {
  const binds = scriptParams(sql)
  let retained = params
  if (previousSql !== undefined && sql.length > previousSql.length) {
    let prefix = 0
    while (prefix < previousSql.length && previousSql[prefix] === sql[prefix]) prefix++
    const inserted = sql.slice(prefix, prefix + sql.length - previousSql.length)
    const previousName = previousSql.slice(0, prefix).match(/(?<!:):([A-Za-z_]\w*)$/)?.[1]
    const extendedName = previousName ? previousName + inserted : ''
    const protectedSet = new Set(protectedNames)
    // Only a suffix inserted at a bind boundary can rename a provisional row.
    // Deletion, replacement, and names carrying user values always remain additive.
    if (previousName && /^\w+$/.test(inserted) && !/\w/.test(previousSql[prefix] ?? '')
      && sql.slice(prefix + inserted.length) === previousSql.slice(prefix)
      && !binds.includes(previousName) && binds.includes(extendedName)
      && !params.some(p => p.name === extendedName) && !protectedSet.has(previousName)) {
      retained = params.map(p => p.name === previousName && p.typeConfirmed === false
        && p.type === 'string' && p.required && p.sourceKey === p.name && !p.source
        && p.nullable === undefined && !p.hasDefault && !p.description && p.exampleValue === undefined
        ? { ...p, name: extendedName, sourceKey: extendedName } : p)
    }
  }
  return mergeParams(retained, binds.map(name => ({ name, sourceKey: name, type: 'string', required: true, typeConfirmed: false })))
}
export function applyExampleImport(params: ParamRow[], payload: string, draft: string): { params: ParamRow[]; payload: string } | null {
  if (!draft.trim()) return null
  const parsed = parseExample(draft)
  if (parsed.error || parsed.nestedKeys.length) return null
  let current: Record<string, unknown> = {}
  try {
    const value = JSON.parse(payload || '{}')
    if (!value || typeof value !== 'object' || Array.isArray(value)) return null
    current = value
  } catch { return null }
  return { params: mergeParams(params, parsed.params), payload: JSON.stringify({ ...JSON.parse(draft), ...current }, null, 2) }
}
export function resultIsCurrent(sent: string, current: string, saved: string, sentRevision: string | null, currentRevision: string | null): boolean {
  return sent === current && sent === saved && !!sentRevision && sentRevision === currentRevision
}
export function savedTestIsCurrent(endpoint: Pick<Endpoint, 'testStatus' | 'testCurrent' | 'revisionId' | 'testedRevisionId'> | null): boolean {
  return endpoint?.testStatus === 'passed' && endpoint.testCurrent !== false
    && !!endpoint.revisionId && endpoint.testedRevisionId === endpoint.revisionId
}
export async function saveThenTest<S, R>(input: EndpointInput, payload: unknown,
  save: (sent: EndpointInput) => Promise<S | null>,
  test: (saved: S, sent: EndpointInput, payload: unknown) => Promise<R>): Promise<R | null> {
  const snapshot = JSON.parse(JSON.stringify(input)) as EndpointInput
  const payloadSnapshot = JSON.parse(JSON.stringify(payload)) as unknown
  const saved = await save(snapshot)
  if (saved === null) return null
  return test(saved, snapshot, payloadSnapshot)
}
export function testRequest(input: EndpointInput, payload: unknown): ScriptTestRequest {
  return { mode: input.mode, workflow: input.workflow, responseMapping: input.responseMapping, method: input.method, datasourceId: input.datasourceId ?? '', sql: input.sql,
    params: input.params.map(row => ({ ...row })), payload, timeoutSec: input.timeoutSec,
    maxReturnRows: input.maxReturnRows, maxAffectedRows: input.maxAffectedRows,
    responseEncoding: input.responseEncoding, responseShape: input.responseShape, responseTemplate: input.responseTemplate,
    successCode: input.successCode, successMessage: input.successMessage,
    failureCode: input.failureCode, failureMessage: input.failureMessage }
}

/** Explicit example action; defaults remain server-side missing-key behavior. */
export function fillExampleValues(payload: Record<string, unknown>, params: ParamRow[]): Record<string, unknown> {
  const result = { ...payload }
  for (const p of params) {
    if (Object.hasOwn(result, p.name) || p.exampleValue === undefined || (p.exampleValue === null && !(p.nullable ?? !p.required))) continue
    Object.defineProperty(result, p.name, { value: JSON.parse(JSON.stringify(p.exampleValue)), enumerable: true, writable: true, configurable: true })
  }
  return result
}
