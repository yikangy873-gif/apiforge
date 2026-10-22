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
import { readPathValue, setPathValue, buildExamplePayload } from './json/requestPath'

function clonePlainObject(obj: Record<string, unknown>): Record<string, unknown> {
  const result: Record<string, unknown> = {}
  for (const key of Object.getOwnPropertyNames(obj)) {
    if (!Object.prototype.hasOwnProperty.call(obj, key)) continue
    const val = (obj as any)[key]
    if (val && typeof val === 'object' && !Array.isArray(val)) {
      Object.defineProperty(result, key, {
        value: clonePlainObject(val as Record<string, unknown>),
        enumerable: true,
        writable: true,
        configurable: true,
      })
    } else {
      Object.defineProperty(result, key, {
        value: val,
        enumerable: true,
        writable: true,
        configurable: true,
      })
    }
  }
  return result
}

export function deepMergeObjects(target: Record<string, unknown>, source: Record<string, unknown>): Record<string, unknown> {
  const result: Record<string, unknown> = clonePlainObject(target || {})
  for (const key of Object.getOwnPropertyNames(source || {})) {
    if (!Object.prototype.hasOwnProperty.call(source, key)) continue
    const sourceVal = (source as any)[key]
    const hasTargetKey = Object.prototype.hasOwnProperty.call(result, key)
    const targetVal = hasTargetKey ? (result as any)[key] : undefined

    if (
      hasTargetKey &&
      sourceVal &&
      typeof sourceVal === 'object' &&
      !Array.isArray(sourceVal) &&
      targetVal &&
      typeof targetVal === 'object' &&
      !Array.isArray(targetVal)
    ) {
      Object.defineProperty(result, key, {
        value: deepMergeObjects(targetVal as Record<string, unknown>, sourceVal as Record<string, unknown>),
        enumerable: true,
        writable: true,
        configurable: true,
      })
    } else if (sourceVal && typeof sourceVal === 'object' && !Array.isArray(sourceVal)) {
      Object.defineProperty(result, key, {
        value: clonePlainObject(sourceVal as Record<string, unknown>),
        enumerable: true,
        writable: true,
        configurable: true,
      })
    } else {
      Object.defineProperty(result, key, {
        value: sourceVal,
        enumerable: true,
        writable: true,
        configurable: true,
      })
    }
  }
  return result
}


export function applyExampleImport(
  params: ParamRow[],
  payload: string,
  draft: string,
  options?: { expandNested?: boolean; customParams?: ParamRow[] },
): { params: ParamRow[]; payload: string } | null {
  if (!draft.trim()) return null
  const parsed = parseExample(draft)
  if (parsed.error) return null
  let current: Record<string, unknown> = {}
  try {
    const value = JSON.parse(payload || '{}')
    if (!value || typeof value !== 'object' || Array.isArray(value)) return null
    current = value
  } catch { return null }
  const importedParams = options?.customParams
    ? options.customParams
    : (options?.expandNested ? parsed.expandedParams : parsed.params)
  const draftObj = JSON.parse(draft)
  const mergedPayload = deepMergeObjects(draftObj, current)
  return { params: mergeParams(params, importedParams), payload: JSON.stringify(mergedPayload, null, 2) }
}
export function resultIsCurrent(sent: string, current: string, saved: string, sentRevision: string | null, currentRevision: string | null): boolean {
  return sent === current && sent === saved && !!sentRevision && sentRevision === currentRevision
}
/** 已保存修订能否发布以后端 publishBlock 为准；旧响应没有该字段时按测试证明字段判断。 */
export function savedTestIsCurrent(endpoint: Pick<Endpoint, 'testStatus' | 'testCurrent' | 'revisionId' | 'testedRevisionId' | 'publishBlock'> | null): boolean {
  if (endpoint && endpoint.publishBlock !== undefined) return endpoint.publishBlock === null && !!endpoint.revisionId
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
export function testRequest(input: EndpointInput, payload: unknown, allowExternalCalls?: boolean): ScriptTestRequest {
  return { mode: input.mode, workflow: input.workflow, responseMapping: input.responseMapping, method: input.method, datasourceId: input.datasourceId ?? '', sql: input.sql,
    params: input.params.map(row => ({ ...row })), payload, timeoutSec: input.timeoutSec,
    maxReturnRows: input.maxReturnRows, maxAffectedRows: input.maxAffectedRows,
    responseEncoding: input.responseEncoding, responseShape: input.responseShape, responseTemplate: input.responseTemplate,
    ...(input.mode !== 'workflow' && input.responseScript !== undefined ? { responseScript: input.responseScript } : {}),
    successCode: input.successCode, successMessage: input.successMessage,
    failureCode: input.failureCode, failureMessage: input.failureMessage,
    pathMode: input.pathMode === undefined ? 'prefixed' : input.pathMode,
    path: input.path,
    successHttpStatus: input.successHttpStatus === undefined ? 200 : input.successHttpStatus,
    transport: input.transport === undefined ? 'https' : input.transport,
    ...(typeof allowExternalCalls === 'boolean' ? { allowExternalCalls } : {}) }
}

export interface ExampleFillResult {
  payload: Record<string, unknown>
  conflicts: string[]
}

/** Explicit example action returning independent result with conflicts report. */
export function fillExampleResult(
  payload: Record<string, unknown>,
  params: ParamRow[],
): ExampleFillResult {
  return buildExamplePayload(params, payload)
}

/** Explicit example action returning pure payload; defaults remain server-side missing-key behavior. */
export function fillExampleValues(
  payload: Record<string, unknown>,
  params: ParamRow[],
): Record<string, unknown> {
  return buildExamplePayload(params, payload).payload
}
