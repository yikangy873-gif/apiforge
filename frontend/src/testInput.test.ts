import { describe, expect, it } from 'vitest'
import {
  captureTestInput,
  computeCurrentTestInputStamp,
  computeTestInputStamp,
  isTestInputDirty,
  restoreTestInput,
  TestInputSession,
  type EndpointTestInput,
} from './testInput'
import type { Endpoint } from './types'

describe('testInput persistence module', () => {
  function makeEndpoint(overrides: Partial<Endpoint> = {}): Endpoint {
    return {
      id: 'ep-1',
      appId: 'app-1',
      name: '测试接口',
      path: '/test',
      method: 'POST',
      contentType: 'application/json',
      datasourceId: 'ds-1',
      jsonExample: '{"staff_id": "example-fallback"}',
      params: [{ name: 'staff_id', type: 'string', required: true, sourceKey: 'staff_id' }],
      sql: 'SELECT :staff_id AS staff_id',
      timeoutSec: 5,
      maxReturnRows: 100,
      maxAffectedRows: 0,
      outputFields: ['staff_id'],
      testStatus: 'passed',
      testedStamp: 'rev-1',
      testedRevisionId: 'rev-1',
      revisionId: 'rev-1',
      testCurrent: true,
      lastTest: null,
      createdAt: '2026-10-13T00:00:00Z',
      updatedAt: '2026-10-13T00:00:00Z',
      published: false,
      publishedRevisionId: null,
      publishedAt: null,
      publishedContract: null,
      callUrl: null,
      testInput: null,
      ...overrides,
    }
  }

  describe('restoreTestInput', () => {
    it('restores testInput payload/headers/query when testInput is non-null', () => {
      const ep = makeEndpoint({
        testInput: {
          payload: { staff_id: 'demo-42', count: 10 },
          headers: { 'X-Auth': 'secret' },
          query: { debug: true },
        },
      })
      const restored = restoreTestInput(ep)
      expect(restored.source).toBe('testInput')
      expect(JSON.parse(restored.testBody)).toEqual({ staff_id: 'demo-42', count: 10 })
      expect(restored.testHeaders).toEqual({ 'X-Auth': 'secret' })
      expect(restored.testQuery).toEqual({ debug: true })
    })

    it('falls back to jsonExample when testInput is null (legacy data)', () => {
      const ep = makeEndpoint({
        testInput: null,
        jsonExample: '{"legacy_id": "old-val"}',
      })
      const restored = restoreTestInput(ep)
      expect(restored.source).toBe('jsonExample')
      expect(restored.testBody).toBe('{"legacy_id": "old-val"}')
      expect(restored.testHeaders).toEqual({})
      expect(restored.testQuery).toEqual({})
    })

    it('does NOT fallback to jsonExample when testInput is explicitly empty object {}', () => {
      const ep = makeEndpoint({
        testInput: {
          payload: {},
          headers: {},
          query: {},
        },
        jsonExample: '{"fallback": "should-not-use"}',
      })
      const restored = restoreTestInput(ep)
      expect(restored.source).toBe('testInput')
      expect(JSON.parse(restored.testBody)).toEqual({})
      expect(restored.testBody).not.toContain('fallback')
    })

    it('accurately preserves value types including false, 0, null, arrays, and nested objects', () => {
      const payload = {
        boolVal: false,
        zeroVal: 0,
        nullVal: null,
        emptyArr: [],
        nested: { a: [1, 2], b: false },
      }
      const ep = makeEndpoint({
        testInput: {
          payload,
          headers: {},
          query: {},
        },
      })
      const restored = restoreTestInput(ep)
      expect(JSON.parse(restored.testBody)).toEqual(payload)
      const parsed = JSON.parse(restored.testBody)
      expect(parsed.boolVal).toBe(false)
      expect(parsed.zeroVal).toBe(0)
      expect(parsed.nullVal).toBeNull()
      expect(Array.isArray(parsed.emptyArr)).toBe(true)
      expect(parsed.nested.b).toBe(false)
    })

    it('returns default empty values for null/new endpoint', () => {
      const restored = restoreTestInput(null)
      expect(restored.source).toBe('empty')
      expect(restored.testBody).toBe('{}')
      expect(restored.testHeaders).toEqual({})
      expect(restored.testQuery).toEqual({})
    })
  })

  describe('captureTestInput', () => {
    it('captures valid JSON testBody and deep clones headers and query', () => {
      const result = captureTestInput('{"staff_id": "demo-42"}', { 'x-token': 'abc' }, { page: 1 })
      expect(result.ok).toBe(true)
      if (result.ok) {
        expect(result.testInput.payload).toEqual({ staff_id: 'demo-42' })
        expect(result.testInput.headers).toEqual({ 'x-token': 'abc' })
        expect(result.testInput.query).toEqual({ page: 1 })
      }
    })

    it('treats empty string as empty object {}', () => {
      const result = captureTestInput('', {}, {})
      expect(result.ok).toBe(true)
      if (result.ok) {
        expect(result.testInput.payload).toEqual({})
      }
    })

    it('rejects invalid JSON syntax', () => {
      const result = captureTestInput('{"staff_id": ')
      expect(result.ok).toBe(false)
      if (!result.ok) {
        expect(result.error).toMatch(/JSON/)
      }
    })

    it('rejects JSON that is not an object (e.g. array, number, string, null)', () => {
      const arrayRes = captureTestInput('[1, 2, 3]')
      expect(arrayRes.ok).toBe(false)

      const numRes = captureTestInput('123')
      expect(numRes.ok).toBe(false)

      const strRes = captureTestInput('"hello"')
      expect(strRes.ok).toBe(false)

      const nullRes = captureTestInput('null')
      expect(nullRes.ok).toBe(false)
    })

    it('converts non-string header values to strings', () => {
      const result = captureTestInput('{}', { 'x-num': 123 as any, 'x-str': 'ok' }, {})
      expect(result.ok).toBe(true)
      if (result.ok) {
        expect(result.testInput.headers).toEqual({ 'x-num': '123', 'x-str': 'ok' })
      }
    })
  })

  describe('stamps and dirty tracking', () => {
    it('determines dirty state accurately', () => {
      const session = new TestInputSession()
      const restored = session.initFromEndpoint(makeEndpoint({
        testInput: { payload: { staff_id: 'demo-42' }, headers: {}, query: {} },
      }))

      // Initially not dirty
      expect(session.isDirty(restored.testBody, restored.testHeaders, restored.testQuery)).toBe(false)

      // Modifying value makes it dirty
      expect(session.isDirty('{"staff_id": "demo-43"}', restored.testHeaders, restored.testQuery)).toBe(true)

      // Reformatting with identical content is not dirty
      expect(session.isDirty('{\n  "staff_id": "demo-42"\n}', restored.testHeaders, restored.testQuery)).toBe(false)

      // Invalid JSON is dirty
      expect(session.isDirty('{"staff_id": ', restored.testHeaders, restored.testQuery)).toBe(true)
    })

    it('updates baseline upon markSaved, clearing dirty state if input matched', () => {
      const session = new TestInputSession()
      session.initFromEndpoint(makeEndpoint({ testInput: null }))

      const input: EndpointTestInput = { payload: { staff_id: 'demo-42' }, headers: {}, query: {} }
      session.markSaved(input)

      expect(session.isDirty('{"staff_id": "demo-42"}', {}, {})).toBe(false)
    })

    it('handles ongoing user typing during async save without losing input or dirty flag', () => {
      const session = new TestInputSession()
      session.initFromEndpoint(makeEndpoint({ testInput: null }))

      // User typed "demo-42"
      const captured = captureTestInput('{"staff_id": "demo-42"}', {}, {})
      expect(captured.ok).toBe(true)
      if (!captured.ok) return

      // While save is in flight, user continues typing "demo-43"
      const currentUserBody = '{"staff_id": "demo-43"}'

      // Save returns with captured input
      session.markSaved(captured.testInput)

      // Current user input "demo-43" is still dirty compared to newly saved "demo-42"
      expect(session.isDirty(currentUserBody, {}, {})).toBe(true)
    })

    it('test input change does not alter endpointStamp or executionStamp', async () => {
      const { endpointStamp, executionStamp } = await import('./stamp')
      const baseInput = {
        name: 'test',
        path: '/test',
        method: 'POST' as const,
        datasourceId: 'ds-1',
        jsonExample: '{}',
        params: [],
        sql: 'SELECT 1',
        timeoutSec: 5,
        maxReturnRows: 100,
        maxAffectedRows: 0,
      }
      const stamp1 = endpointStamp(baseInput)
      const exec1 = executionStamp(baseInput)

      // Even if testInput is attached to input payload, stamps remain identical
      const withTestInput = {
        ...baseInput,
        testInput: { payload: { a: 1 }, headers: {}, query: {} },
      }
      const stamp2 = endpointStamp(withTestInput)
      const exec2 = executionStamp(withTestInput)

      expect(stamp1).toBe(stamp2)
      expect(exec1).toBe(exec2)
    })

    it('switching endpoints completely isolates test input state', () => {
      const session = new TestInputSession()
      const epA = makeEndpoint({ id: 'ep-a', testInput: { payload: { a: 1 }, headers: {}, query: {} } })
      const epB = makeEndpoint({ id: 'ep-b', testInput: { payload: { b: 2 }, headers: {}, query: {} } })

      // Open epA
      const restoredA = session.initFromEndpoint(epA)
      expect(JSON.parse(restoredA.testBody)).toEqual({ a: 1 })
      expect(session.isDirty(restoredA.testBody, {}, {})).toBe(false)

      // User types edits on epA
      const dirtyBodyA = '{"a": 999}'
      expect(session.isDirty(dirtyBodyA, {}, {})).toBe(true)

      // Switch to epB
      const restoredB = session.initFromEndpoint(epB)
      expect(JSON.parse(restoredB.testBody)).toEqual({ b: 2 })
      expect(session.isDirty(restoredB.testBody, {}, {})).toBe(false)
      // epA's dirty edits do not affect epB
      expect(session.isDirty('{"b": 2}', {}, {})).toBe(false)
    })
  })
})
