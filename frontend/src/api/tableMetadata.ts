import { ApiError } from './client'
import { tableKey, type CatalogTable, type SqlTableAnalysis, type TableSelection, type TableStructure } from '../tableContext'

interface ClientOptions { timeoutMs?: number; ttlMs?: number; now?: () => number; maxQueueSize?: number }
interface ListOptions { schema?: string; search?: string; offset?: number; refresh?: boolean }
interface CatalogResult { tables: CatalogTable[]; hasMore: boolean }
interface QueuedTask {
  type: 'catalog' | 'structure' | 'sql'
  datasourceId?: string
  key: string
  group?: string
  start: () => void
  cancel: () => void
}
const aborted = () => new DOMException('请求已取消', 'AbortError')

/** Isolated from execution APIs. At most two requests; one attempt and a finite deadline. */
export function createTableMetadataClient(options: ClientOptions = {}) {
  const now = options.now || Date.now
  const timeoutMs = options.timeoutMs ?? 7_000
  const ttlMs = options.ttlMs ?? 60_000
  const maxQueueSize = options.maxQueueSize ?? 32
  const cache = new Map<string, { expires: number; value: unknown }>()
  const pending = new Map<string, Promise<unknown>>()
  const controllers = new Set<AbortController>()
  const activeTasks = new Set<QueuedTask>()
  const queue: QueuedTask[] = []
  const activeGroups = new Set<string>()
  let active = 0
  let disposed = false
  const base = typeof import.meta.env.VITE_API_BASE === 'string' && import.meta.env.VITE_API_BASE
    ? import.meta.env.VITE_API_BASE.replace(/\/$/, '') : typeof window === 'undefined' ? 'http://127.0.0.1:18080' : ''

  function pump() {
    while (!disposed && active < 2 && queue.length) {
      const index = queue.findIndex(task => !task.group || !activeGroups.has(task.group))
      if (index < 0) return
      const [task] = queue.splice(index, 1)
      task.start()
    }
  }

  function cancelMatching(predicate: (task: QueuedTask) => boolean) {
    const queuedToCancel: QueuedTask[] = []
    for (let i = queue.length - 1; i >= 0; i--) {
      if (predicate(queue[i])) {
        queuedToCancel.push(queue.splice(i, 1)[0])
      }
    }
    for (const task of queuedToCancel) {
      pending.delete(task.key)
      task.cancel()
    }
    const activeToCancel: QueuedTask[] = []
    for (const task of activeTasks) {
      if (predicate(task)) {
        activeToCancel.push(task)
      }
    }
    for (const task of activeToCancel) {
      pending.delete(task.key)
      task.cancel()
    }
  }

  function request<T>(
    key: string,
    path: string,
    init: RequestInit,
    cached = true,
    refresh = false,
    group?: string,
    type: 'catalog' | 'structure' | 'sql' = 'structure',
    datasourceId?: string
  ): Promise<T> {
    if (disposed) return Promise.reject(aborted())
    const cachedValue = cache.get(key)
    if (cached && !refresh && cachedValue && cachedValue.expires > now()) return Promise.resolve(cachedValue.value as T)
    const existing = pending.get(key)
    if (existing) return existing as Promise<T>

    if (queue.length >= maxQueueSize) {
      return Promise.reject(new ApiError('请求排队过多，请稍后重试', 429, { reason: 'QUEUE_OVERFLOW' }))
    }

    const result = new Promise<T>((resolve, reject) => {
      const controller = new AbortController()
      controllers.add(controller)
      let timedOut = false
      let started = false
      let settled = false
      let task: QueuedTask
      const cleanup = () => {
        if (settled) return
        settled = true
        clearTimeout(timer)
        controllers.delete(controller)
        activeTasks.delete(task)
        if (started) {
          active--
          if (group) activeGroups.delete(group)
        } else {
          const index = queue.indexOf(task)
          if (index >= 0) queue.splice(index, 1)
        }
        pump()
      }
      controller.signal.addEventListener('abort', () => {
        reject(timedOut ? new Error('读取数据表超时，请稍后重试') : aborted())
        cleanup()
      }, { once: true })
      // Includes time in queue so large selections cannot leave unlimited pending work.
      const timer = setTimeout(() => { timedOut = true; controller.abort() }, timeoutMs)
      task = {
        type,
        datasourceId,
        key,
        group,
        cancel: () => controller.abort(),
        start: () => {
          if (settled) return
          started = true
          active++
          activeTasks.add(task)
          if (group) activeGroups.add(group)
          void (async () => {
            try {
              const response = await fetch(`${base}${path}`, { ...init, signal: controller.signal })
              const data: unknown = await response.json()
              if (!response.ok) {
                const reason = data && typeof data === 'object' ? (data as { message?: string; reason?: string }).message || (data as { reason?: string }).reason : undefined
                throw new ApiError(reason || `读取数据表失败（${response.status}）`, response.status, data)
              }
              if (settled || disposed) return
              if (cached) {
                const shouldCache = type !== 'sql' || (data as SqlTableAnalysis | undefined)?.status === 'valid'
                if (shouldCache) {
                  // Bound memory for long workbench sessions.
                  if (cache.size >= 200) cache.delete(cache.keys().next().value!)
                  cache.set(key, { expires: now() + ttlMs, value: data })
                }
              }
              resolve(data as T)
            } catch (error) { if (!settled) reject(error) }
            finally { cleanup() }
          })()
        },
      }
      queue.push(task); pump()
    })
    pending.set(key, result)
    const remove = () => { if (pending.get(key) === result) pending.delete(key) }
    void result.then(remove, remove)
    return result
  }

  return {
    listTables(datasourceId: string, options: ListOptions = {}): Promise<CatalogResult> {
      const params = new URLSearchParams({ schema: options.schema || '', search: options.search || '', limit: '50', offset: String(options.offset || 0), refresh: String(Boolean(options.refresh)) })
      const key = JSON.stringify(['catalog', datasourceId, options.schema || '', options.search || '', options.offset || 0])
      return request(key, `/api/datasources/${encodeURIComponent(datasourceId)}/tables?${params}`, { method: 'GET' }, true, options.refresh, datasourceId, 'catalog', datasourceId)
    },
    getStructure(datasourceId: string, table: TableSelection, refresh = false): Promise<TableStructure> {
      const params = new URLSearchParams({ schema: table.schema || '', name: table.name, refresh: String(refresh) })
      return request(JSON.stringify(['structure', datasourceId, tableKey(table)]), `/api/datasources/${encodeURIComponent(datasourceId)}/table-structure?${params}`, { method: 'GET' }, true, refresh, datasourceId, 'structure', datasourceId)
    },
    analyzeSql(sql: string): Promise<SqlTableAnalysis> {
      return request(JSON.stringify(['sql', sql]), '/api/sql/tables', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ sql }) }, true, false, undefined, 'sql')
    },
    cancelCatalog(datasourceId?: string) {
      cancelMatching(task => task.type === 'catalog' && (!datasourceId || task.datasourceId === datasourceId))
    },
    cancelAnalysis() {
      cancelMatching(task => task.type === 'sql')
    },
    dispose() {
      disposed = true
      cancelMatching(() => true)
      controllers.forEach(controller => controller.abort())
      cache.clear(); pending.clear()
    },
  }
}
