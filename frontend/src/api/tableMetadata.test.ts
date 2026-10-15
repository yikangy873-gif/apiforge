import { afterEach, describe, expect, it, vi } from 'vitest'
import { createTableMetadataClient } from './tableMetadata'

const response = (data: unknown, status = 200) => new Response(JSON.stringify(data), { status, headers: { 'Content-Type': 'application/json' } })
const tick = async () => { for (let i = 0; i < 8; i++) await Promise.resolve() }
const detail = { schema: 'public', name: 'orders', columns: [], foreignKeys: [], fetchedAt: 'now' }
const clients: ReturnType<typeof createTableMetadataClient>[] = []
function client(options = {}) { const value = createTableMetadataClient(options); clients.push(value); return value }
afterEach(() => { clients.splice(0).forEach(c => c.dispose()); vi.unstubAllGlobals(); vi.useRealTimers() })

describe('bounded read-only table metadata client', () => {
  it('uses encoded contracts and sends SQL only to the static analysis endpoint', async () => {
    const fetch = vi.fn(async (url: string) => response(url.includes('/sql/tables') ? { status: 'valid', tables: [] } : url.includes('table-structure') ? detail : { tables: [], hasMore: false }))
    vi.stubGlobal('fetch', fetch)
    const api = client()
    await api.listTables('id/1', { schema: 'sales', search: '订单', offset: 50 })
    await api.getStructure('id/1', { schema: '', name: 'order items' })
    await api.analyzeSql('SELECT * FROM orders WHERE id = :id')
    expect(fetch.mock.calls[0][0]).toContain('/api/datasources/id%2F1/tables?schema=sales&search=%E8%AE%A2%E5%8D%95&limit=50&offset=50&refresh=false')
    expect(fetch.mock.calls[1][0]).toContain('/table-structure?schema=&name=order+items&refresh=false')
    expect(fetch.mock.calls[2][0]).toContain('/api/sql/tables')
    expect((fetch.mock.calls[2] as unknown as [string, RequestInit])[1]).toMatchObject({ method: 'POST', body: JSON.stringify({ sql: 'SELECT * FROM orders WHERE id = :id' }) })
  })
  it('reuses in-flight work and cached structures until TTL; refresh and datasource changes bypass cache', async () => {
    let time = 0
    const fetch = vi.fn(async () => response(detail)); vi.stubGlobal('fetch', fetch)
    const api = client({ now: () => time, ttlMs: 60_000 })
    const a = api.getStructure('a', { schema: 'public', name: 'orders' })
    const b = api.getStructure('a', { schema: 'public', name: 'orders' })
    expect(a).toBe(b)
    await a
    await api.getStructure('a', { schema: 'public', name: 'orders' })
    expect(fetch).toHaveBeenCalledTimes(1)
    await api.getStructure('b', { schema: 'public', name: 'orders' })
    await api.getStructure('a', { schema: 'public', name: 'orders' }, true)
    time = 60_001
    await api.getStructure('a', { schema: 'public', name: 'orders' })
    expect(fetch).toHaveBeenCalledTimes(4)
  })
  it('serializes metadata per datasource and cancels queued work on disposal', async () => {
    const finish: (() => void)[] = []
    const fetch = vi.fn((_url: string, init: RequestInit) => new Promise<Response>((resolve, reject) => {
      finish.push(() => resolve(response(detail)))
      init.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')), { once: true })
    })); vi.stubGlobal('fetch', fetch)
    const api = client()
    const requests = [1, 2, 3, 4].map(n => api.getStructure('a', { schema: '', name: String(n) }).catch(e => e))
    await tick(); expect(fetch).toHaveBeenCalledTimes(1)
    finish[0](); await tick(); expect(fetch).toHaveBeenCalledTimes(2)
    api.dispose(); await Promise.all(requests)
    expect(fetch).toHaveBeenCalledTimes(2)
  })
  it('allows SQL analysis in the second slot while a datasource metadata read is pending', async () => {
    const fetch = vi.fn((_url: string, init: RequestInit) => new Promise<Response>((_resolve, reject) => { init.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError'))) }))
    vi.stubGlobal('fetch', fetch)
    const api = client()
    const requests = [api.getStructure('a', { schema: '', name: '1' }), api.getStructure('a', { schema: '', name: '2' }), api.analyzeSql('SELECT 1')].map(p => p.catch(e => e))
    await tick()
    expect(fetch).toHaveBeenCalledTimes(2)
    expect(fetch.mock.calls[1][0]).toContain('/api/sql/tables')
    api.dispose(); await Promise.all(requests)
  })
  it('times out once, reports permission errors, and does not cache failures', async () => {
    vi.useFakeTimers()
    const fetch = vi.fn((_url: string, init: RequestInit) => new Promise<Response>((_resolve, reject) => init.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')))))
    vi.stubGlobal('fetch', fetch)
    const api = client({ timeoutMs: 7_000 })
    const pending = api.getStructure('a', { schema: '', name: 'orders' }).catch(e => e)
    await vi.advanceTimersByTimeAsync(7_001)
    expect((await pending).message).toContain('超时')
    expect(fetch).toHaveBeenCalledTimes(1)
    fetch.mockImplementation(async () => response({ message: '无权读取该表结构' }, 403))
    await expect(api.getStructure('a', { schema: '', name: 'orders' })).rejects.toThrow('无权读取该表结构')
    await expect(api.getStructure('a', { schema: '', name: 'orders' })).rejects.toThrow('无权读取该表结构')
    expect(fetch).toHaveBeenCalledTimes(3)
  })
  it('reuses successful SQL analysis results and avoids duplicate parsing', async () => {
    const fetch = vi.fn(async () => response({ status: 'valid', tables: [{ schema: 'public', name: 'users', aliases: [], roles: [] }] }))
    vi.stubGlobal('fetch', fetch)
    const api = client()
    const res1 = await api.analyzeSql('SELECT * FROM users')
    const res2 = await api.analyzeSql('SELECT * FROM users')
    expect(res1).toEqual(res2)
    expect(fetch).toHaveBeenCalledTimes(1)
  })
  it('does not cache unverified or invalid SQL analysis results, allowing subsequent re-fetch while caching valid results', async () => {
    const fetch = vi.fn()
      .mockResolvedValueOnce(new Response(JSON.stringify({ status: 'unverified', message: 'SQL 尚未完整', tables: [] }), { status: 200 }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ status: 'valid', tables: [{ schema: '', name: 'users', aliases: [], roles: [] }] }), { status: 200 }))
    vi.stubGlobal('fetch', fetch)
    const api = client()
    // 1st call returns unverified: not cached
    const res1 = await api.analyzeSql('SELECT * FROM users')
    expect(res1.status).toBe('unverified')
    expect(fetch).toHaveBeenCalledTimes(1)

    // 2nd call for same SQL: must fetch again
    const res2 = await api.analyzeSql('SELECT * FROM users')
    expect(res2.status).toBe('valid')
    expect(fetch).toHaveBeenCalledTimes(2)

    // 3rd call for same SQL: reuses valid result from cache, no network fetch
    const res3 = await api.analyzeSql('SELECT * FROM users')
    expect(res3.status).toBe('valid')
    expect(fetch).toHaveBeenCalledTimes(2)
  })
  it('enforces bounded queue size, coalescing identical keys first before rejecting overflow', async () => {
    const fetch = vi.fn((_url: string, init: RequestInit) => new Promise<Response>((_resolve, reject) => {
      init.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')), { once: true })
    }))
    vi.stubGlobal('fetch', fetch)
    // Concurrency limit is 2. With maxQueueSize = 2, total in-flight (2) + queue (2) = 4 max distinct requests.
    const api = client({ maxQueueSize: 2 })
    // Fill 2 active slots
    const r1 = api.getStructure('d1', { schema: '', name: 't1' }).catch(e => e)
    const r2 = api.getStructure('d2', { schema: '', name: 't2' }).catch(e => e)
    await tick()
    // Fill 2 queue slots with different keys
    const q1 = api.getStructure('d1', { schema: '', name: 't3' }).catch(e => e)
    const p4 = api.getStructure('d1', { schema: '', name: 't4' })
    const q2 = p4.catch(e => e)
    // Coalesce same key: should return exact in-flight promise and NOT throw overflow error
    const p4Duplicate = api.getStructure('d1', { schema: '', name: 't4' })
    expect(p4Duplicate).toBe(p4)
    // 5th distinct request overflows queue
    await expect(api.getStructure('d1', { schema: '', name: 't5' })).rejects.toThrow(/队列|排队/)
    api.dispose()
    await Promise.all([r1, r2, q1, q2])
  })
  it('supports targeted cancellation for catalog and analysis without canceling structure requests', async () => {
    let resolveStructure!: (res: Response) => void
    const fetch = vi.fn((url: string, init: RequestInit) => new Promise<Response>((resolve, reject) => {
      if (url.includes('table-structure')) {
        resolveStructure = resolve
      }
      init.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')), { once: true })
    }))
    vi.stubGlobal('fetch', fetch)
    const api = client()
    // Start a structure request
    const pStructure = api.getStructure('d1', { schema: '', name: 't1' })
    await tick()
    // Queue a catalog request and an analysis request
    const pCatalog = api.listTables('d1', { search: 'orders' }).catch(e => e)
    const pAnalysis = api.analyzeSql('SELECT * FROM t2').catch(e => e)
    // Cancel catalog
    api.cancelCatalog('d1')
    const catalogErr = await pCatalog
    expect(catalogErr.name).toBe('AbortError')

    // Cancel analysis
    api.cancelAnalysis()
    const analysisErr = await pAnalysis
    expect(analysisErr.name).toBe('AbortError')

    // Structure request should still finish successfully!
    resolveStructure(response(detail))
    const structResult = await pStructure
    expect(structResult.name).toBe('orders')
  })
  it('immediately re-requesting same key after cancelCatalog and cancelAnalysis creates fresh request and succeeds', async () => {
    let callCount = 0
    const fetch = vi.fn(async (url: string, init: RequestInit) => {
      callCount++
      if (init.signal?.aborted) throw new DOMException('Aborted', 'AbortError')
      if (url.includes('/sql/tables')) return response({ status: 'valid', tables: [] })
      if (url.includes('/tables')) return response({ tables: [{ schema: 'public', name: 'orders' }], hasMore: false })
      return response(detail)
    })
    vi.stubGlobal('fetch', fetch)
    const api = client()

    // 1. Catalog: start request, cancel immediately, and re-request same key synchronously
    const p1 = api.listTables('d1', { search: 'orders' })
    api.cancelCatalog('d1')
    // Synchronously request same key again: should NOT return aborted p1!
    const p2 = api.listTables('d1', { search: 'orders' })
    expect(p2).not.toBe(p1)
    await expect(p1).rejects.toThrow(/取消|Abort/)
    const res2 = await p2
    expect(res2.tables[0].name).toBe('orders')

    // 2. SQL: start analysis, cancel immediately, and re-request same key synchronously
    const s1 = api.analyzeSql('SELECT * FROM test_orders')
    api.cancelAnalysis()
    const s2 = api.analyzeSql('SELECT * FROM test_orders')
    expect(s2).not.toBe(s1)
    await expect(s1).rejects.toThrow(/取消|Abort/)
    const resSql = await s2
    expect(resSql.status).toBe('valid')
  })
  it('cancels all queued catalog requests without accidentally starting them during cleanup', async () => {
    let activeFetchCount = 0
    const finishActive: (() => void)[] = []
    const fetch = vi.fn((url: string, init: RequestInit) => new Promise<Response>((resolve, reject) => {
      if (url.includes('table-structure')) {
        activeFetchCount++
        finishActive.push(() => resolve(response(detail)))
      } else {
        // Catalog request
        activeFetchCount++
        resolve(response({ tables: [], hasMore: false }))
      }
      init.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')), { once: true })
    }))
    vi.stubGlobal('fetch', fetch)
    const api = client()

    // Fill 2 active concurrency slots with structure requests
    const s1 = api.getStructure('d1', { schema: '', name: 's1' })
    const s2 = api.getStructure('d2', { schema: '', name: 's2' })
    await tick()
    expect(activeFetchCount).toBe(2)

    // Queue 3 catalog requests
    const c1 = api.listTables('d1', { search: 'c1' }).catch(e => e)
    const c2 = api.listTables('d1', { search: 'c2' }).catch(e => e)
    const c3 = api.listTables('d1', { search: 'c3' }).catch(e => e)

    // Cancel all catalog requests
    api.cancelCatalog('d1')

    // Finish active structure requests
    finishActive[0](); finishActive[1]()
    await tick()

    // None of the queued catalog requests should have started fetch
    expect(activeFetchCount).toBe(2)
    const [err1, err2, err3] = await Promise.all([c1, c2, c3])
    expect(err1.name).toBe('AbortError')
    expect(err2.name).toBe('AbortError')
    expect(err3.name).toBe('AbortError')
    await Promise.all([s1, s2])
  })
})
