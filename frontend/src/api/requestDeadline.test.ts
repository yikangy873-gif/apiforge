import { afterEach, expect, it, vi } from 'vitest'
import { getApp, invokeOpen, testRevision, testScript } from './client'

afterEach(() => { vi.useRealTimers(); vi.unstubAllGlobals() })

function stalledFetch(bodyOnly = false) {
  let signal: AbortSignal | undefined
  const fetch = vi.fn((_url: unknown, init?: RequestInit) => {
    signal = init?.signal ?? undefined
    const pending = new Promise<never>((_, reject) => signal?.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')), { once: true }))
    return bodyOnly ? Promise.resolve({ status: 200, ok: true, headers: new Headers({ 'X-Request-Id': 'slow-body' }), text: () => pending } as unknown as Response) : pending
  })
  vi.stubGlobal('fetch', fetch)
  return { fetch, signal: () => signal }
}

it.each([false, true])('bounds management wait including response body (body only: %s)', async (bodyOnly) => {
  vi.useFakeTimers()
  const stalled = stalledFetch(bodyOnly)
  const result = getApp('app').catch(error => error)
  expect(stalled.signal()).toBeInstanceOf(AbortSignal)
  await vi.advanceTimersByTimeAsync(30_000)
  const error = await result
  expect(error.code).toBe('REQUEST_TIMEOUT')
  expect(error.message).toContain('结果未确认')
  expect(error.message).not.toContain('没有执行')
  expect(stalled.signal()?.aborted).toBe(true)
  expect(stalled.fetch).toHaveBeenCalledTimes(1)
  expect(vi.getTimerCount()).toBe(0)
})

it('uses the configured long script budget and never retries on timeout', async () => {
  vi.useFakeTimers()
  const stalled = stalledFetch()
  const result = testScript('a', 'e', { method: 'POST', datasourceId: 'd', sql: 'SELECT 1', params: [], payload: {}, timeoutSec: 120, maxReturnRows: 1, maxAffectedRows: 1 })
  expect(stalled.signal()).toBeInstanceOf(AbortSignal)
  await vi.advanceTimersByTimeAsync(30_000)
  expect(stalled.signal()?.aborted).toBe(false)
  await vi.advanceTimersByTimeAsync(105_000)
  const response = await result
  expect(response.unreachable).toBe(true)
  if (response.unreachable) expect(response.reason).toContain('结果未确认')
  expect(stalled.fetch).toHaveBeenCalledTimes(1)
  expect(vi.getTimerCount()).toBe(0)
})

it.each([200, 204, 500])('cleans up the deadline after completed response status %s', async (status) => {
  vi.useFakeTimers()
  let signal: AbortSignal | undefined
  const fetch = vi.fn(async (_url: unknown, init?: RequestInit) => {
    signal = init?.signal ?? undefined
    return new Response(status === 204 ? null : '{}', { status })
  })
  vi.stubGlobal('fetch', fetch)
  await getApp('a').catch(() => undefined)
  expect(signal).toBeInstanceOf(AbortSignal)
  expect(fetch).toHaveBeenCalledTimes(1)
  expect(vi.getTimerCount()).toBe(0)
})

it('retains uncertain outcome for transport failures without a retry', async () => {
  const fetch = vi.fn(async () => { throw new TypeError('Failed to fetch') })
  vi.stubGlobal('fetch', fetch)
  const result = await testScript('a', 'e', { method: 'POST', datasourceId: 'd', sql: 'SELECT 1', params: [], payload: {}, timeoutSec: 1, maxReturnRows: 1, maxAffectedRows: 1 })
  expect(result.unreachable).toBe(true)
  if (result.unreachable) { expect(result.reason).toContain('结果未确认'); expect(result.reason).not.toContain('没有执行') }
  expect(fetch).toHaveBeenCalledTimes(1)
})

it('aborts a formal call while reading the body and preserves its request id', async () => {
  vi.useFakeTimers()
  const stalled = stalledFetch(true)
  const result = invokeOpen('/orders', {}, { method: 'POST', timeoutSec: 120 }).catch(error => error)
  await vi.advanceTimersByTimeAsync(30_000)
  expect(stalled.signal()?.aborted).toBe(false)
  await vi.advanceTimersByTimeAsync(105_000)
  const error = await result
  expect(error.code).toBe('REQUEST_TIMEOUT')
  expect(error.requestId).toBe('slow-body')
  expect(error.message).toContain('结果未确认')
  expect(stalled.fetch).toHaveBeenCalledTimes(1)
  expect(vi.getTimerCount()).toBe(0)
})

it('supports long historical execution budgets and keeps timeout hints out of the payload', async () => {
  vi.useFakeTimers()
  const stalled = stalledFetch()
  const result = testRevision('a', 'e', 'rev', { payload: {} }, 120).catch(error => error)
  await vi.advanceTimersByTimeAsync(30_000)
  expect(stalled.signal()?.aborted).toBe(false)
  await vi.advanceTimersByTimeAsync(105_000)
  expect((await result).code).toBe('REQUEST_TIMEOUT')
  expect(JSON.parse(String(stalled.fetch.mock.calls[0][1]?.body))).toEqual({ payload: {}, headers: {}, query: {} })
  expect(stalled.fetch).toHaveBeenCalledTimes(1)
  expect(vi.getTimerCount()).toBe(0)
})

it('uses the maximum permitted server execution budget when the published budget is unavailable', async () => {
  vi.useFakeTimers()
  const stalled = stalledFetch()
  const result = invokeOpen('/orders').catch(error => error)
  await vi.advanceTimersByTimeAsync(3_600_000)
  expect(stalled.signal()?.aborted).toBe(false)
  await vi.advanceTimersByTimeAsync(15_000)
  expect((await result).code).toBe('REQUEST_TIMEOUT')
  expect(stalled.fetch).toHaveBeenCalledTimes(1)
  expect(vi.getTimerCount()).toBe(0)
})
