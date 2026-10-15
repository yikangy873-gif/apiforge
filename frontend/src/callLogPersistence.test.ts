import { afterEach, expect, it, vi } from 'vitest'
import { normalizeCallLogsResult, normalizeEndpointCall } from './open/call'
import { listCallLogs, listEndpointCalls, normalizeRevisionDetail } from './api/client'

afterEach(() => vi.unstubAllGlobals())

it('preserves the log persistence envelope and request correlation independently of execution outcome', () => {
  const persistence = { durable: false, failureCount: 2, pendingCount: 1, pendingLimit: 100, droppedCount: 3, lastFailureAt: '2026-10-15T04:00:00Z', lastFailureCode: 'LOG_PERSIST_FAILED' }
  const result = normalizeCallLogsResult({ items: [{ id: 'log', outcome: 'success', requestId: 'request-1', durable: false }], total: 1, persistence })
  expect(result.persistence).toEqual(persistence)
  expect(result.items[0].requestId).toBe('request-1')
  expect(result.items[0].durable).toBe(false)
  expect(result.items[0].outcome).toBe('success')
})

it('does not invent persistence confirmation for older or malformed responses', () => {
  expect(normalizeCallLogsResult({ items: [] }).persistence).toBeUndefined()
  const result = normalizeCallLogsResult({ persistence: { durable: 'true', failureCount: -1, pendingCount: '0', pendingLimit: 1.5, droppedCount: Number.NaN } })
  expect(result.persistence).toMatchObject({ durable: null, failureCount: null, pendingCount: null, pendingLimit: null, droppedCount: null })
  expect(normalizeEndpointCall({ durable: 'true', requestId: 42 }).durable).toBeNull()
  expect(normalizeEndpointCall({ durable: 'true', requestId: 42 }).requestId).toBe('')
})

it('keeps immutable revision execution timeout and refuses invalid values', () => {
  expect(normalizeRevisionDetail({ revisionId: 'old', timeoutSec: 120 }).timeoutSec).toBe(120)
  for (const invalid of [0, -1, 3601, '120', Number.NaN, undefined]) {
    expect(normalizeRevisionDetail({ revisionId: 'old', timeoutSec: invalid }).timeoutSec).toBeUndefined()
  }
})

it('retains persistence metadata in global and endpoint log API responses', async () => {
  const persistence = { durable: false, failureCount: 1, pendingCount: 1, pendingLimit: 100, droppedCount: 0, lastFailureAt: null, lastFailureCode: 'LOG_PERSIST_FAILED' }
  const fetch = vi.fn(async () => new Response(JSON.stringify({ items: [{ requestId: 'req-2', durable: false, outcome: 'success' }], persistence })))
  vi.stubGlobal('fetch', fetch)
  const global = await listCallLogs()
  const endpoint = await listEndpointCalls('a', 'e')
  expect(global.persistence).toEqual(persistence)
  expect(endpoint.persistence).toEqual(persistence)
  expect(endpoint.calls[0]).toMatchObject({ requestId: 'req-2', durable: false, outcome: 'success' })
  expect(fetch).toHaveBeenCalledTimes(2)
})
