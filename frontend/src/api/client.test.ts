import { afterEach, expect, it, vi } from 'vitest'
import { testScript } from './client'
afterEach(() => vi.unstubAllGlobals())
it('preserves backend result metadata, actual rows, response preview and omission flags', async () => {
  const body = { field: 'id', committed: false, outcome: 'passed', rolledBack: true, limitExceeded: null, statements: [], outputFields: ['n'],
    result: { statementIndex: 1, columns: [{ name: 'n', dbType: 'int4', jsonType: 'number', nullable: true }], rows: [{ n: 2 }], rowCount: 300, previewTruncated: true },
    responsePreview: { status: 200, body: null, omitted: true } }
  vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify(body), { status: 200, headers: { 'Content-Type': 'application/json' } })))
  const result = await testScript('a', 'e', { method: 'POST', datasourceId: 'd', sql: 'SELECT 2 AS n', params: [], payload: {}, timeoutSec: 5, maxReturnRows: 1000, maxAffectedRows: 1 })
  expect(result.unreachable).toBe(false)
  if (!result.unreachable) { expect(result.field).toBe('id'); expect(result.result).toEqual(body.result); expect(result.responsePreview).toEqual(body.responsePreview) }
})

it('preserves requestPath in endpoint params and test requests without dropping fields', async () => {
  const paramWithNested = {
    sourceKey: 'state',
    name: 'state',
    requestPath: 'data.state',
    type: 'string' as const,
    required: true,
  }
  const mockEndpoint = {
    id: 'ep-nest',
    appId: 'app-1',
    name: 'nested-test',
    path: '/nested',
    method: 'POST',
    datasourceId: null,
    jsonExample: '{"data":{"state":"X"}}',
    params: [paramWithNested],
    sql: 'SELECT 1',
    timeoutSec: 5,
    maxReturnRows: 100,
    maxAffectedRows: 0,
  }

  let capturedBody: unknown = null
  vi.stubGlobal('fetch', vi.fn(async (_url: string, init?: RequestInit) => {
    if (init?.body) capturedBody = JSON.parse(String(init.body))
    return new Response(JSON.stringify(mockEndpoint), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }))

  const { getEndpoint, updateEndpoint } = await import('./client')
  const ep = await getEndpoint('app-1', 'ep-nest')
  expect(ep.params[0].requestPath).toBe('data.state')

  await updateEndpoint('app-1', 'ep-nest', mockEndpoint as any)
  expect((capturedBody as any).params[0].requestPath).toBe('data.state')
})
