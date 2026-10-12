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
