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
    rowVersion: 1,
    testInput: mockEndpoint.testInput,
  } as any)
  expect(capturedBody).toMatchObject({ testInput: mockEndpoint.testInput, rowVersion: 1 })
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
    rowVersion: 2,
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

it('normalizes transport defaulting to https and filters callUrls to only strings across publish receipt, endpoint and summaries', async () => {
  const {
    normalizePublishResult,
    normalizeEndpoint,
    normalizeEndpointSummary,
    normalizeRevisionSummary,
    normalizeRevisionDetail,
  } = await import('./client')

  // 1. Missing transport defaults to https, callUrls non-strings filtered
  const pubDefault = normalizePublishResult({
    ok: true,
    callUrl: 'POST https://api.example.com:18443/orders',
    callUrls: ['POST https://api.example.com:18443/orders', 123, null, undefined, {}],
    publishedContract: {
      revisionId: 'r-pub',
      path: '/orders',
    },
  })
  expect(pubDefault.transport).toBe('https')
  expect(pubDefault.callUrls).toEqual(['POST https://api.example.com:18443/orders'])
  expect(pubDefault.publishedContract?.transport).toBe('https')

  // 2. Explicit transport preserved in receipt & callUrls with multiple strings preserved
  const pubBoth = normalizePublishResult({
    ok: true,
    transport: 'both',
    callUrl: 'POST https://api.example.com:18443/orders',
    callUrls: [
      'POST https://api.example.com:18443/orders',
      'POST http://127.0.0.1:18080/orders',
    ],
    publishedContract: {
      revisionId: 'r-pub-2',
      path: '/orders',
      transport: 'both',
    },
  })
  expect(pubBoth.transport).toBe('both')
  expect(pubBoth.callUrls).toEqual([
    'POST https://api.example.com:18443/orders',
    'POST http://127.0.0.1:18080/orders',
  ])
  expect(pubBoth.publishedContract?.transport).toBe('both')

  // 3. Endpoint normalization
  const epDefault = normalizeEndpoint({
    id: 'ep-1',
    name: 'test',
    path: '/orders',
    callUrls: ['POST https://...', 42, null] as any,
    publishedContract: { revisionId: 'r1', path: '/orders' } as any,
  } as any)
  expect(epDefault.transport).toBe('https')
  expect(epDefault.callUrls).toEqual(['POST https://...'])
  expect(epDefault.publishedContract?.transport).toBe('https')

  const epHttp = normalizeEndpoint({
    id: 'ep-2',
    name: 'test',
    path: '/orders',
    transport: 'http',
    publishedContract: { revisionId: 'r2', path: '/orders', transport: 'http' } as any,
  } as any)
  expect(epHttp.transport).toBe('http')
  expect(epHttp.publishedContract?.transport).toBe('http')

  // 4. Summaries and detail
  const epSum = normalizeEndpointSummary({ id: 'ep-1', name: 't', path: '/o' })
  expect(epSum?.transport).toBe('https')

  const revSum = normalizeRevisionSummary({ revisionId: 'rev-1', path: '/o' })
  expect(revSum?.transport).toBe('https')

  const revDetail = normalizeRevisionDetail({ revisionId: 'rev-1', method: 'GET', path: '/o', transport: 'both' })
  expect(revDetail.transport).toBe('both')

  const revDetailDefault = normalizeRevisionDetail({ revisionId: 'rev-2', method: 'POST', path: '/o' })
  expect(revDetailDefault.transport).toBe('https')
})

it('fetchTransportInfo returns parsed data on success and null on failure or 404', async () => {
  const { fetchTransportInfo, normalizeTransportInfo } = await import('./client')

  // 1. Success parsing
  const mockTransport = {
    https: { enabled: true, port: 18443, baseUrl: 'https://api.example.com' },
    http: { enabled: false, port: null, baseUrl: null },
  }
  vi.stubGlobal('fetch', vi.fn(async () => {
    return new Response(JSON.stringify(mockTransport), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    })
  }))
  const info = await fetchTransportInfo()
  expect(info).toEqual(mockTransport)

  // 2. 404 Not Found returns null without throwing
  vi.stubGlobal('fetch', vi.fn(async () => {
    return new Response('Not Found', { status: 404 })
  }))
  const notFound = await fetchTransportInfo()
  expect(notFound).toBeNull()

  // 3. Network error returns null without throwing
  vi.stubGlobal('fetch', vi.fn(async () => {
    throw new TypeError('Failed to fetch')
  }))
  const networkErr = await fetchTransportInfo()
  expect(networkErr).toBeNull()

  // 4. normalizeTransportInfo handles invalid objects
  expect(normalizeTransportInfo(null)).toBeNull()
  expect(normalizeTransportInfo('invalid')).toBeNull()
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

it('sends read rowVersion in updateApp, updateDatasource, updateEndpoint, and rollbackEndpoint, and preserves new rowVersion from invalidateDatasource', async () => {
  const requests: Array<{ url: string; method: string; body: any }> = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const method = init?.method ?? 'GET'
    const body = init?.body ? JSON.parse(String(init.body)) : null
    requests.push({ url, method, body })
    if (url.endsWith('/api/apps/app-1') && method === 'PUT') {
      return new Response(
        JSON.stringify({ id: 'app-1', name: body.name, code: body.code, endpointCount: 0, rowVersion: 5, createdAt: '', updatedAt: '' }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    }
    if (url.endsWith('/api/datasources/ds-1') && method === 'PUT') {
      return new Response(
        JSON.stringify({ id: 'ds-1', ...body, rowVersion: 4, status: 'verified', references: [] }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    }
    if (url.endsWith('/api/datasources/ds-1/invalidate') && method === 'POST') {
      return new Response(
        JSON.stringify({
          id: 'ds-1',
          name: '主库',
          dbType: 'postgresql',
          host: '127.0.0.1',
          port: 5432,
          database: 'app',
          schema: 'public',
          username: 'postgres',
          options: '',
          rowVersion: 5,
          status: 'stale',
          references: [],
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    }
    if (url.endsWith('/api/apps/app-1/endpoints/ep-1') && method === 'PUT') {
      return new Response(
        JSON.stringify({ ...body, id: 'ep-1', appId: 'app-1', rowVersion: 8, params: [], outputFields: [] }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    }
    if (url.endsWith('/api/apps/app-1/endpoints/ep-1/rollback') && method === 'POST') {
      return new Response(
        JSON.stringify({
          id: 'ep-1',
          appId: 'app-1',
          name: 'ep',
          path: '/ep',
          method: 'POST',
          datasourceId: 'ds-1',
          params: [],
          sql: 'SELECT 1',
          timeoutSec: 5,
          maxReturnRows: 100,
          maxAffectedRows: 0,
          rowVersion: 9,
          outputFields: [],
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    }
    if (url.endsWith('/api/apps/app-1/endpoints/ep-1/rollback-publish') && method === 'POST') {
      return new Response(JSON.stringify({
        id: 'ep-1', appId: 'app-1', name: 'ep', path: '/ep', method: 'POST', datasourceId: 'ds-1',
        params: [], sql: 'SELECT 1', timeoutSec: 5, maxReturnRows: 100, maxAffectedRows: 0,
        rowVersion: 10, published: true, publishedRevisionNumber: 5, cacheReady: true,
        cacheRevisionNumber: 5, cacheRefreshedAt: '2026-10-19T13:00:00+08:00', outputFields: [],
      }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    throw new Error(`Unexpected request: ${method} ${url}`)
  }))

  const { updateApp, updateDatasource, invalidateDatasource, updateEndpoint, rollbackEndpoint, rollbackAndPublishEndpoint } = await import('./client')

  const updatedApp = await updateApp('app-1', { name: '新应用名', code: 'app_code', rowVersion: 4 })
  expect(requests[0].body).toEqual({ name: '新应用名', code: 'app_code', rowVersion: 4 })
  expect(updatedApp.rowVersion).toBe(5)

  const updatedDs = await updateDatasource('ds-1', {
    name: '主库',
    dbType: 'postgresql',
    host: '127.0.0.1',
    port: 5432,
    database: 'app',
    schema: 'public',
    username: 'postgres',
    options: '',
    rowVersion: 3,
  })
  expect(requests[1].body).toMatchObject({ name: '主库', rowVersion: 3 })
  expect(updatedDs.rowVersion).toBe(4)

  const invalidatedDs = await invalidateDatasource('ds-1')
  expect(invalidatedDs.rowVersion).toBe(5)
  expect(invalidatedDs.status).toBe('stale')

  const updatedEp = await updateEndpoint('app-1', 'ep-1', {
    name: 'ep',
    path: '/ep',
    method: 'POST',
    datasourceId: 'ds-1',
    jsonExample: '{}',
    params: [],
    sql: 'SELECT 1',
    timeoutSec: 5,
    maxReturnRows: 100,
    maxAffectedRows: 0,
    rowVersion: 7,
  })
  expect(requests[3].body).toMatchObject({ name: 'ep', rowVersion: 7 })
  expect(updatedEp.rowVersion).toBe(8)

  const rolledEp = await rollbackEndpoint('app-1', 'ep-1', { revisionId: 'rev-old', rowVersion: 8 })
  expect(requests[4].body).toEqual({ revisionId: 'rev-old', rowVersion: 8 })
  expect(rolledEp.rowVersion).toBe(9)

  const publishedRollback = await rollbackAndPublishEndpoint('app-1', 'ep-1', { revisionId: 'rev-old', rowVersion: 9 })
  expect(requests[5].url).toContain('/rollback-publish')
  expect(requests[5].body).toEqual({ revisionId: 'rev-old', rowVersion: 9 })
  expect(publishedRollback.publishedRevisionNumber).toBe(5)
  expect(publishedRollback.cacheRevisionNumber).toBe(5)
})

it('rejects missing or invalid rowVersion before sending network requests for updateApp, updateDatasource, updateEndpoint, and rollbackEndpoint', async () => {
  const fetchSpy = vi.fn()
  vi.stubGlobal('fetch', fetchSpy)

  const { updateApp, updateDatasource, updateEndpoint, rollbackEndpoint } = await import('./client')

  await expect(updateApp('app-1', { name: 'A', code: 'a' } as any)).rejects.toThrow(/版本|重新加载/)
  await expect(updateApp('app-1', { name: 'A', code: 'a', rowVersion: 0 } as any)).rejects.toThrow(/版本|重新加载/)

  await expect(
    updateDatasource('ds-1', {
      name: '主库',
      dbType: 'postgresql',
      host: '127.0.0.1',
      port: 5432,
      database: 'app',
      schema: 'public',
      username: 'postgres',
      options: '',
    } as any)
  ).rejects.toThrow(/版本|重新加载/)

  await expect(
    updateEndpoint('app-1', 'ep-1', {
      name: 'ep',
      path: '/ep',
      method: 'POST',
      datasourceId: 'ds-1',
      params: [],
      sql: 'SELECT 1',
      timeoutSec: 5,
      maxReturnRows: 100,
      maxAffectedRows: 0,
    } as any)
  ).rejects.toThrow(/版本|重新加载/)

  await expect(rollbackEndpoint('app-1', 'ep-1', { revisionId: 'rev-1' } as any)).rejects.toThrow(/版本|重新加载/)
  expect(fetchSpy).not.toHaveBeenCalled()
})

it('enforces rowVersion round-trip and conflict protection in localStore for App, Datasource, and Endpoint', async () => {
  const { createStore } = await import('./localStore')
  const map = new Map<string, string>()
  const store = createStore({
    getItem: (key) => map.get(key) ?? null,
    setItem: (key, value) => {
      map.set(key, value)
    },
    removeItem: (key) => {
      map.delete(key)
    },
  })

  const createdApp = store.createApp({ name: '订单中心', code: 'order_center' })
  expect(createdApp.rowVersion).toBe(1)
  expect(() => store.updateApp(createdApp.id, { name: '无版本覆盖', code: 'order_center' } as any)).toThrow()
  const updatedApp = store.updateApp(createdApp.id, { name: '订单中心V2', code: 'order_center', rowVersion: 1 })
  expect(updatedApp.rowVersion).toBe(2)
  expect(() => store.updateApp(createdApp.id, { name: '旧版本覆盖', code: 'order_center', rowVersion: 1 })).toThrow(/已被他人更新|VERSION_CONFLICT/)
  expect(store.getApp(createdApp.id).name).toBe('订单中心V2')

  const createdDs = store.createDatasource({
    name: '订单主库',
    dbType: 'postgresql',
    host: '127.0.0.1',
    port: 5432,
    database: 'orders',
    schema: 'public',
    username: 'postgres',
    password: 'secret',
    options: '',
  })
  expect(createdDs.rowVersion).toBe(1)
  expect(() =>
    store.updateDatasource(createdDs.id, {
      name: '无版本更新',
      dbType: 'postgresql',
      host: '127.0.0.1',
      port: 5432,
      database: 'orders',
      schema: 'public',
      username: 'postgres',
      options: '',
    } as any)
  ).toThrow()
  const updatedDs = store.updateDatasource(createdDs.id, {
    name: '订单主库V2',
    dbType: 'postgresql',
    host: '127.0.0.1',
    port: 5432,
    database: 'orders',
    schema: 'public',
    username: 'postgres',
    options: '',
    rowVersion: 1,
  })
  expect(updatedDs.rowVersion).toBe(2)
  const invalidatedDs = store.invalidateDatasource(createdDs.id)
  expect(invalidatedDs.rowVersion).toBe(3)
  expect(() =>
    store.updateDatasource(createdDs.id, {
      name: '失效前旧版本覆盖',
      dbType: 'postgresql',
      host: '127.0.0.1',
      port: 5432,
      database: 'orders',
      schema: 'public',
      username: 'postgres',
      options: '',
      rowVersion: 2,
    })
  ).toThrow(/已被他人更新|VERSION_CONFLICT/)
  expect(store.getDatasource(createdDs.id).name).toBe('订单主库V2')
})

it('sends POST /api/apps/{appId}/endpoints/{endpointId}/cache/refresh and returns cache result', async () => {
  let capturedPath: string | null = null
  let capturedMethod: string | null = null
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    capturedPath = url
    capturedMethod = init?.method ?? null
    const res = {
      cacheReady: true,
      requestPath: '/api/open/orders/list',
      message: '接口缓存已刷新',
    }
    return new Response(JSON.stringify(res), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }))

  const { refreshEndpointCache } = await import('./client')
  const result = await refreshEndpointCache('app-1', 'ep-1')

  expect(capturedMethod).toBe('POST')
  expect(capturedPath).toContain('/api/apps/app-1/endpoints/ep-1/cache/refresh')
  expect(result.cacheReady).toBe(true)
  expect(result.requestPath).toBe('/api/open/orders/list')
  expect(result.message).toBe('接口缓存已刷新')
})

it('sends POST /api/cache/published/refresh-all and returns all cache result', async () => {
  let capturedPath: string | null = null
  let capturedMethod: string | null = null
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    capturedPath = url
    capturedMethod = init?.method ?? null
    const res = {
      cacheReady: true,
      written: 7,
      failed: 0,
      namespace: 'lingye:published-route:v1:test-ns',
      message: '已完成全部接口缓存刷新',
    }
    return new Response(JSON.stringify(res), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }))

  const { refreshAllPublishedRouteCache } = await import('./client')
  const result = await refreshAllPublishedRouteCache()

  expect(capturedMethod).toBe('POST')
  expect(capturedPath).toContain('/api/cache/published/refresh-all')
  expect(result.cacheReady).toBe(true)
  expect(result.written).toBe(7)
  expect(result.failed).toBe(0)
  expect(result.namespace).toBe('lingye:published-route:v1:test-ns')
  expect(result.message).toBe('已完成全部接口缓存刷新')
})

it('throws ApiError when refreshEndpointCache encounters 503 ROUTE_CACHE_UNAVAILABLE', async () => {
  vi.stubGlobal('fetch', vi.fn(async () => {
    return new Response(JSON.stringify({ code: 'ROUTE_CACHE_UNAVAILABLE', message: '已发布接口缓存未启用' }), {
      status: 503,
      headers: { 'Content-Type': 'application/json' },
    })
  }))

  const { refreshEndpointCache, ApiError } = await import('./client')
  await expect(refreshEndpointCache('app-1', 'ep-1')).rejects.toThrow(ApiError)
})
