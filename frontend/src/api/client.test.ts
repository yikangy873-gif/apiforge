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

it('parses valid revisionNumber and testedRevisionNumber in asScriptTest, rejecting invalid values', async () => {
  const { asScriptTest } = await import('./client')

  const validData = {
    committed: false,
    outcome: 'passed',
    rolledBack: true,
    limitExceeded: null,
    statements: [],
    outputFields: [],
    revisionId: 'uuid-1',
    revisionNumber: 2,
    testedRevisionNumber: 2,
  }
  const parsedValid = asScriptTest(validData)
  expect(parsedValid?.revisionNumber).toBe(2)
  expect(parsedValid?.testedRevisionNumber).toBe(2)

  const invalidData = {
    ...validData,
    revisionNumber: '2', // string must not be coerced
    testedRevisionNumber: -1, // negative must be rejected
  }
  const parsedInvalid = asScriptTest(invalidData)
  expect(parsedInvalid?.revisionNumber).toBeUndefined()
  expect(parsedInvalid?.testedRevisionNumber).toBeUndefined()
})

it('parses revisionNumber and publishedRevisionNumber in normalizePublishResult and normalizes publishedContract', async () => {
  const { normalizePublishResult } = await import('./client')

  const raw = {
    ok: true,
    message: '发布成功',
    callUrl: 'POST http://127.0.0.1:18080/api/open/demo/test',
    revisionId: 'uuid-pub',
    revisionNumber: 3,
    publishedRevisionId: 'uuid-pub',
    publishedRevisionNumber: 3,
    publishedContract: {
      revisionId: 'uuid-pub',
      method: 'POST',
      path: '/test',
      contentType: 'application/json',
      jsonExample: '{}',
      params: [],
    },
  }

  const result = normalizePublishResult(raw)
  expect(result.revisionNumber).toBe(3)
  expect(result.publishedRevisionNumber).toBe(3)
  expect(result.publishedContract?.revisionNumber).toBe(3)

  // Legacy publish response without revision numbers
  const legacy = {
    ok: true,
    message: '发布成功',
    revisionId: 'uuid-legacy',
    publishedRevisionId: 'uuid-legacy',
  }
  const legacyResult = normalizePublishResult(legacy)
  expect(legacyResult.revisionNumber).toBeUndefined()
  expect(legacyResult.publishedRevisionNumber).toBeUndefined()
})

it('normalizes endpoint, summary, and revision summaries, discarding invalid numbers without guessing', async () => {
  const { normalizeEndpoint, normalizeEndpointSummary, normalizeRevisionSummary } = await import('./client')

  const rawEp = {
    id: 'ep-1',
    revisionId: 'uuid-1',
    revisionNumber: 2.5 as any, // float rejected
    testedRevisionId: 'uuid-1',
    testedRevisionNumber: '2' as any, // string rejected
    publishedRevisionId: 'uuid-1',
    publishedRevisionNumber: 1, // valid
  }
  const ep = normalizeEndpoint(rawEp as any)
  expect(ep.revisionNumber).toBeNull()
  expect(ep.testedRevisionNumber).toBeNull()
  expect(ep.publishedRevisionNumber).toBe(1)

  const rawSummary = {
    id: 'ep-1',
    name: 'test',
    revisionNumber: 5,
    testedRevisionNumber: 0, // 0 rejected
    publishedRevisionNumber: null,
  }
  const summary = normalizeEndpointSummary(rawSummary)
  expect(summary?.revisionNumber).toBe(5)
  expect(summary?.testedRevisionNumber).toBeNull()
  expect(summary?.publishedRevisionNumber).toBeNull()

  const rawRev = {
    revisionId: 'uuid-rev',
    revisionNumber: 4,
    currentDraft: true,
  }
  const rev = normalizeRevisionSummary(rawRev)
  expect(rev?.revisionNumber).toBe(4)

  const legacyRev = {
    revisionId: 'uuid-rev-legacy',
    revisionNumber: undefined,
  }
  const parsedLegacyRev = normalizeRevisionSummary(legacyRev)
  expect(parsedLegacyRev?.revisionNumber).toBeUndefined()
})

it('normalizes pathMode, successHttpStatus and requestPath across endpoint, summaries and publish receipt', async () => {
  const { normalizeEndpoint, normalizeEndpointSummary, normalizeRevisionSummary, normalizePublishResult } = await import('./client')

  // 1. Missing fields default to prefixed / 200
  const defaultEp = normalizeEndpoint({
    id: 'ep-1',
    name: 'test',
    path: '/staff/query',
  } as any)
  expect(defaultEp.pathMode).toBe('prefixed')
  expect(defaultEp.successHttpStatus).toBe(200)

  // 2. Custom route and 201 are preserved
  const customEp = normalizeEndpoint({
    id: 'ep-2',
    name: 'custom',
    path: '/staff/query',
    pathMode: 'custom',
    successHttpStatus: 201,
    publishedContract: {
      revisionId: 'r1',
      path: '/staff/query',
    },
  } as any)
  expect(customEp.pathMode).toBe('custom')
  expect(customEp.successHttpStatus).toBe(201)
  expect(customEp.publishedContract?.pathMode).toBe('prefixed')
  expect(customEp.publishedContract?.successHttpStatus).toBe(200)

  // 3. Invalid explicit values remain visible for validation, never silently become 200
  const invalidStatusEp = normalizeEndpoint({
    id: 'ep-3',
    path: '/test',
    successHttpStatus: 204, // excluded
  } as any)
  expect(invalidStatusEp.successHttpStatus).toBe(204)

  // 4. Endpoint summary normalization
  const summary = normalizeEndpointSummary({
    id: 'ep-sum',
    name: 'sum',
    path: '/partner/orders',
    pathMode: 'custom',
    successHttpStatus: 202,
    requestPath: '/partner/orders',
  })
  expect(summary?.pathMode).toBe('custom')
  expect(summary?.successHttpStatus).toBe(202)
  expect(summary?.requestPath).toBe('/partner/orders')

  // 5. Revision summary normalization
  const rev = normalizeRevisionSummary({
    revisionId: 'rev-custom',
    path: '/staff/query',
    pathMode: 'custom',
    successHttpStatus: 207,
    requestPath: '/staff/query',
  })
  expect(rev?.pathMode).toBe('custom')
  expect(rev?.successHttpStatus).toBe(207)
  expect(rev?.requestPath).toBe('/staff/query')

  // 6. Publish result normalization
  const pub = normalizePublishResult({
    ok: true,
    path: '/partner/orders',
    pathMode: 'custom',
    successHttpStatus: 201,
    requestPath: '/partner/orders',
    callUrl: 'POST http://127.0.0.1:18080/partner/orders',
    publishedContract: {
      revisionId: 'rev-pub',
      path: '/partner/orders',
    },
  })
  expect(pub.pathMode).toBe('custom')
  expect(pub.successHttpStatus).toBe(201)
  expect(pub.requestPath).toBe('/partner/orders')
  expect(pub.publishedContract?.pathMode).toBe('custom')
  expect(pub.publishedContract?.successHttpStatus).toBe(201)
  expect(pub.publishedContract?.requestPath).toBe('/partner/orders')
})

it('listCallLogs sends query parameters correctly and normalizes response items and total', async () => {
  let capturedUrl: string | null = null
  let capturedMethod: string | null = null

  const mockResponse = {
    items: [
      {
        id: 'call-101',
        at: '2026-10-14T11:20:00Z',
        appId: 'app-alpha',
        appCode: 'alpha',
        appName: 'Alpha App',
        endpointId: 'ep-omega',
        endpointName: 'Omega Endpoint',
        method: 'GET',
        path: '/api/open/alpha/orders',
        revisionId: 'rev-99',
        revisionNumber: 5,
        clientAddress: '10.0.0.1',
        requestParams: { user: 'u1' },
        outcome: 'success',
        resultCode: '0000',
        httpStatus: 200,
        durationMs: 0,
        rowCount: 10,
        errorMessage: null,
        errorId: null,
        test: false,
        source: 'published',
      },
    ],
    total: 142,
    limit: 20,
    offset: 40,
  }

  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    capturedUrl = url
    capturedMethod = init?.method ?? 'GET'
    return new Response(JSON.stringify(mockResponse), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    })
  }))

  const { listCallLogs } = await import('./client')
  const result = await listCallLogs({
    appId: 'app-alpha',
    endpointId: 'ep-omega',
    outcome: 'success',
    limit: 20,
    offset: 40,
  })

  expect(capturedMethod).toBe('GET')
  expect(capturedUrl).toContain('/api/admin/call-logs')
  expect(capturedUrl).toContain('appId=app-alpha')
  expect(capturedUrl).toContain('endpointId=ep-omega')
  expect(capturedUrl).toContain('outcome=success')
  expect(capturedUrl).toContain('limit=20')
  expect(capturedUrl).toContain('offset=40')

  expect(result.total).toBe(142)
  expect(result.limit).toBe(20)
  expect(result.offset).toBe(40)
  expect(result.items).toHaveLength(1)
  expect(result.items[0].id).toBe('call-101')
  expect(result.items[0].appId).toBe('app-alpha')
  expect(result.items[0].endpointId).toBe('ep-omega')
  expect(result.items[0].revisionNumber).toBe(5)
  expect(result.items[0].revisionLabel).toBe('v5')
  expect(result.items[0].outcome).toBe('success')
  expect(result.items[0].durationMs).toBe(0)
  expect(result.items[0].durationLabel).toBe('0 ms')
})

it('listCallLogs does not swallow exceptions and throws ApiError on failure', async () => {
  vi.stubGlobal('fetch', vi.fn(async () => {
    return new Response(JSON.stringify({ code: 'INVALID_ARGUMENT', message: '非法 outcome 筛选' }), {
      status: 400,
      headers: { 'Content-Type': 'application/json' },
    })
  }))

  const { listCallLogs } = await import('./client')
  await expect(listCallLogs({ outcome: 'invalid' as any })).rejects.toThrow('非法 outcome 筛选')
})

it('getRevision calls management endpoint and normalizes read-only revision detail', async () => {
  let capturedUrl: string | null = null
  let capturedMethod: string | null = null

  const mockDetail = {
    revisionId: 'rev-uuid-1',
    revisionNumber: 8,
    published: true,
    currentDraft: false,
    mode: 'script',
    method: 'POST',
    path: '/staff',
    pathMode: 'prefixed',
    successHttpStatus: 200,
    requestPath: '/api/open/staff_query/staff',
    contentType: 'application/json',
    datasourceId: 'ds-uuid-1',
    datasourceName: '本机演示库',
    jsonExample: '{"id": 1}',
    params: [],
    responseEncoding: 'legacy',
    responseShape: 'rows',
    responseTemplate: '',
    successCode: '0000',
    successMessage: '成功',
    failureCode: '9999',
    failureMessage: '失败',
  }

  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    capturedUrl = url
    capturedMethod = init?.method ?? 'GET'
    return new Response(JSON.stringify(mockDetail), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    })
  }))

  const { getRevision } = await import('./client')
  const detail = await getRevision('app-1', 'ep-1', 'rev-uuid-1')

  expect(capturedMethod).toBe('GET')
  expect(capturedUrl).toContain('/api/apps/app-1/endpoints/ep-1/revisions/rev-uuid-1')
  expect(detail.revisionId).toBe('rev-uuid-1')
  expect(detail.revisionNumber).toBe(8)
  expect(detail.published).toBe(true)
  expect(detail.currentDraft).toBe(false)
  expect(detail.requestPath).toBe('/api/open/staff_query/staff')
  expect(detail.datasourceName).toBe('本机演示库')
  expect(detail.successHttpStatus).toBe(200)
  expect((detail as any).sql).toBeUndefined()
})

it('getRevision maps 404 error to "版本试运行接口暂不可用" ApiError', async () => {
  vi.stubGlobal('fetch', vi.fn(async () => {
    return new Response(JSON.stringify({ code: 'NOT_FOUND', message: '修订不存在' }), {
      status: 404,
      headers: { 'Content-Type': 'application/json' },
    })
  }))

  const { getRevision } = await import('./client')
  await expect(getRevision('app-1', 'ep-1', 'non-existent')).rejects.toThrow('版本试运行接口暂不可用')
})

it('testRevision sends trial request with payload, headers, query and parses result', async () => {
  let capturedUrl: string | null = null
  let capturedMethod: string | null = null
  let capturedBody: any = null

  const mockTestResult = {
    outcome: 'passed',
    committed: false,
    rolledBack: true,
    transactionStatus: 'rolled_back',
    limitExceeded: null,
    statements: [],
    outputFields: ['n'],
    source: 'revision_test',
    draft: true,
    revisionId: 'rev-uuid-1',
    revisionNumber: 8,
    durationMs: 15,
    responsePreview: {
      status: 201,
      body: { n: 7 },
      omitted: false,
    },
    requestId: 'req-trial-101',
  }

  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    capturedUrl = url
    capturedMethod = init?.method ?? 'POST'
    capturedBody = init?.body ? JSON.parse(String(init.body)) : null
    return new Response(JSON.stringify(mockTestResult), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    })
  }))

  const { testRevision } = await import('./client')
  const res = await testRevision('app-1', 'ep-1', 'rev-uuid-1', {
    payload: { id: 1 },
    headers: { 'x-trace': 'trace-1' },
    query: { verbose: 'true' },
  })

  expect(capturedMethod).toBe('POST')
  expect(capturedUrl).toContain('/api/apps/app-1/endpoints/ep-1/revisions/rev-uuid-1/test')
  expect(capturedBody).toEqual({
    payload: { id: 1 },
    headers: { 'x-trace': 'trace-1' },
    query: { verbose: 'true' },
  })
  expect(res.unreachable).toBe(false)
  if (!res.unreachable) {
    expect(res.outcome).toBe('passed')
    expect(res.rolledBack).toBe(true)
    expect(res.source).toBe('revision_test')
    expect(res.draft).toBe(true)
    expect(res.durationMs).toBe(15)
    expect(res.responsePreview?.status).toBe(201)
    expect(res.responsePreview?.body).toEqual({ n: 7 })
    expect(res.requestId).toBe('req-trial-101')
  }
})

it('testRevision maps 404 to "版本试运行接口暂不可用" and does not fallback to invokeOpen', async () => {
  vi.stubGlobal('fetch', vi.fn(async () => {
    return new Response(JSON.stringify({ code: 'NOT_FOUND', message: '修订不存在' }), {
      status: 404,
      headers: { 'Content-Type': 'application/json' },
    })
  }))

  const { testRevision } = await import('./client')
  await expect(testRevision('app-1', 'ep-1', 'non-existent')).rejects.toThrow('版本试运行接口暂不可用')
})
