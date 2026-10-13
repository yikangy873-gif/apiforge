import type { Endpoint } from './types'

export interface EndpointTestInput {
  payload: Record<string, unknown>
  headers: Record<string, string>
  query: Record<string, unknown>
}

export interface RestoredTestInput {
  testBody: string
  testHeaders: Record<string, string>
  testQuery: Record<string, unknown>
  source: 'testInput' | 'jsonExample' | 'empty'
}

export type CaptureResult =
  | { ok: true; testInput: EndpointTestInput }
  | { ok: false; error: string }

function stableStringify(value: unknown): string {
  if (value === null || typeof value !== 'object') {
    return JSON.stringify(value)
  }
  if (Array.isArray(value)) {
    return '[' + value.map(stableStringify).join(',') + ']'
  }
  const obj = value as Record<string, unknown>
  const keys = Object.keys(obj).sort()
  return '{' + keys.map(k => JSON.stringify(k) + ':' + stableStringify(obj[k])).join(',') + '}'
}

/**
 * Computes canonical stamp for a valid EndpointTestInput.
 */
export function computeTestInputStamp(input: EndpointTestInput | null | undefined): string {
  if (!input) return ''
  return stableStringify({
    payload: input.payload ?? {},
    headers: input.headers ?? {},
    query: input.query ?? {},
  })
}

/**
 * Computes current stamp from user's editing state (testBody text, testHeaders, testQuery).
 * If testBody is valid JSON object, computes canonical stamp so reformatting doesn't mark dirty.
 * If testBody is invalid JSON, uses raw text prefix so it stays dirty against valid saved stamp.
 */
export function computeCurrentTestInputStamp(
  testBody: string,
  headers: Record<string, string> = {},
  query: Record<string, unknown> = {},
): string {
  const trimmed = testBody.trim()
  try {
    const parsed = JSON.parse(trimmed || '{}')
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      return stableStringify({
        payload: parsed,
        headers: headers ?? {},
        query: query ?? {},
      })
    }
  } catch {
    // invalid JSON syntax
  }
  return 'raw:' + stableStringify({
    rawBody: testBody,
    headers: headers ?? {},
    query: query ?? {},
  })
}

/**
 * Validates and captures current workbench test inputs into an EndpointTestInput.
 */
export function captureTestInput(
  testBody: string,
  headers: Record<string, string> = {},
  query: Record<string, unknown> = {},
): CaptureResult {
  const trimmed = testBody.trim()
  let parsed: unknown
  try {
    parsed = JSON.parse(trimmed || '{}')
  } catch {
    return { ok: false, error: '测试请求 JSON 语法无效，请修正后再保存' }
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    return { ok: false, error: '测试请求须为 JSON 对象' }
  }

  const cleanHeaders: Record<string, string> = {}
  if (headers && typeof headers === 'object' && !Array.isArray(headers)) {
    for (const [k, v] of Object.entries(headers)) {
      if (typeof v === 'string') {
        cleanHeaders[k] = v
      } else if (v !== undefined && v !== null) {
        cleanHeaders[k] = String(v)
      }
    }
  }

  const cleanQuery: Record<string, unknown> = query && typeof query === 'object' && !Array.isArray(query)
    ? JSON.parse(JSON.stringify(query))
    : {}

  return {
    ok: true,
    testInput: {
      payload: parsed as Record<string, unknown>,
      headers: cleanHeaders,
      query: cleanQuery,
    },
  }
}

/**
 * Restores test input from Endpoint details.
 * Prioritizes ep.testInput (even if payload is {}), falling back to ep.jsonExample for legacy records.
 */
export function restoreTestInput(endpoint: Partial<Endpoint> | null | undefined): RestoredTestInput {
  if (!endpoint) {
    return {
      testBody: '{}',
      testHeaders: {},
      testQuery: {},
      source: 'empty',
    }
  }

  if (endpoint.testInput !== null && endpoint.testInput !== undefined) {
    const p = endpoint.testInput.payload ?? {}
    return {
      testBody: JSON.stringify(p, null, 2),
      testHeaders: endpoint.testInput.headers ? JSON.parse(JSON.stringify(endpoint.testInput.headers)) : {},
      testQuery: endpoint.testInput.query ? JSON.parse(JSON.stringify(endpoint.testInput.query)) : {},
      source: 'testInput',
    }
  }

  return {
    testBody: endpoint.jsonExample?.trim() || '{}',
    testHeaders: {},
    testQuery: {},
    source: endpoint.jsonExample?.trim() ? 'jsonExample' : 'empty',
  }
}

export function isTestInputDirty(currentStamp: string, savedStamp: string): boolean {
  return currentStamp !== savedStamp
}

/**
 * Manages test input baseline and dirty tracking for a page session.
 */
export class TestInputSession {
  savedStamp = ''

  initFromEndpoint(endpoint: Partial<Endpoint> | null): RestoredTestInput {
    const restored = restoreTestInput(endpoint)
    this.savedStamp = computeCurrentTestInputStamp(restored.testBody, restored.testHeaders, restored.testQuery)
    return restored
  }

  markSaved(testInput: EndpointTestInput): void {
    this.savedStamp = computeTestInputStamp(testInput)
  }

  isDirty(testBody: string, headers: Record<string, string>, query: Record<string, unknown>): boolean {
    const current = computeCurrentTestInputStamp(testBody, headers, query)
    return current !== this.savedStamp
  }
}
