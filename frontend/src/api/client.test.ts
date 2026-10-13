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

it('sends expectedRevisionId in publishEndpoint request body', async () => {
  let capturedBody: unknown = null
  let capturedMethod: string | null = null
  let capturedPath: string | null = null
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    capturedPath = url
    capturedMethod = init?.method ?? null
    capturedBody = init?.body ? JSON.parse(String(init.body)) : null
    const res = {
      ok: true,
      blocked: false,
      message: '发布成功',
      callUrl: 'POST http://127.0.0.1:18080/api/open/demo/n',
      revisionId: 'rev-1',
      publishedRevisionId: 'rev-1',
      publishedAt: '2026-10-13T07:00:00Z',
      publishedContract: {
        revisionId: 'rev-1',
        method: 'POST',
        path: '/n',
        contentType: 'application/json',
        jsonExample: '{}',
        params: [],
      },
      requestId: 'req-publish-1',
    }
    return new Response(JSON.stringify(res), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }))

  const { publishEndpoint } = await import('./client')
  const result = await publishEndpoint('app-1', 'ep-1', 'rev-1')

  expect(capturedMethod).toBe('POST')
  expect(capturedPath).toContain('/api/apps/app-1/endpoints/ep-1/publish')
  expect(capturedBody).toEqual({ expectedRevisionId: 'rev-1' })
  expect(result.ok).toBe(true)
  expect(result.blocked).toBe(false)
  expect(result.publishedAt).toBe('2026-10-13T07:00:00Z')
  expect(result.publishedContract?.revisionId).toBe('rev-1')
  expect(result.callUrl).toBe('POST http://127.0.0.1:18080/api/open/demo/n')
  expect(result.requestId).toBe('req-publish-1')
})

it('normalizes 409 PUBLISH_REVISION_CONFLICT response correctly without throwing unhandled error', async () => {
  const conflictPayload = {
    code: 'PUBLISH_REVISION_CONFLICT',
    field: 'expectedRevisionId',
    expectedRevisionId: 'rev-old',
    currentRevisionId: 'rev-new',
    ok: false,
    blocked: true,
    message: '接口草稿已变化，本次未发布。请重新加载并确认测试版本。',
    blockReasons: [
      { code: 'PUBLISH_REVISION_CONFLICT', message: '接口草稿已变化，本次未发布。请重新加载并确认测试版本。' }
    ],
    requestId: 'req-conflict-409',
  }

  vi.stubGlobal('fetch', vi.fn(async () => {
    return new Response(JSON.stringify(conflictPayload), {
      status: 409,
      headers: { 'Content-Type': 'application/json' },
    })
  }))

  const { publishEndpoint } = await import('./client')
  const result = await publishEndpoint('app-1', 'ep-1', 'rev-old')

  expect(result.ok).toBe(false)
  expect(result.blocked).toBe(true)
  expect(result.code).toBe('PUBLISH_REVISION_CONFLICT')
  expect(result.expectedRevisionId).toBe('rev-old')
  expect(result.currentRevisionId).toBe('rev-new')
  expect(result.message).toContain('接口草稿已变化')
  expect(result.blockReasons[0].code).toBe('PUBLISH_REVISION_CONFLICT')
  expect(result.requestId).toBe('req-conflict-409')
})

it('preserves testInput in getEndpoint, createEndpoint, and updateEndpoint', async () => {
  const mockEndpoint = {
    id: 'ep-1',
    appId: 'app-1',
    name: 'test',
    path: '/test',
    method: 'POST',
    datasourceId: null,
    jsonExample: '{}',
    params: [],
    sql: 'SELECT 1',
    timeoutSec: 5,
    maxReturnRows: 100,
    maxAffectedRows: 0,
    testInput: {
      payload: { staff_id: 'demo-42' },
      headers: { 'X-Custom': 'value' },
      query: { filter: true },
    },
  }

  let capturedBody: unknown = null
  vi.stubGlobal('fetch', vi.fn(async (_url: string, init?: RequestInit) => {
    if (init?.body) capturedBody = JSON.parse(String(init.body))
    return new Response(JSON.stringify(mockEndpoint), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }))

  const { getEndpoint, createEndpoint, updateEndpoint } = await import('./client')

  const fetched = await getEndpoint('app-1', 'ep-1')
  expect(fetched.testInput).toEqual(mockEndpoint.testInput)

  const created = await createEndpoint('app-1', {
    ...mockEndpoint,
    testInput: mockEndpoint.testInput,
  } as any)
  expect(capturedBody).toMatchObject({ testInput: mockEndpoint.testInput })
  expect(created.testInput).toEqual(mockEndpoint.testInput)

  const updated = await updateEndpoint('app-1', 'ep-1', {
    ...mockEndpoint,
    testInput: mockEndpoint.testInput,
  } as any)
  expect(capturedBody).toMatchObject({ testInput: mockEndpoint.testInput })
  expect(updated.testInput).toEqual(mockEndpoint.testInput)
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
