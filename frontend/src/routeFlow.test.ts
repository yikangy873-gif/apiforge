import { afterEach, describe, expect, it, vi } from 'vitest'
import { createEndpoint, getEndpoint, invokeOpen, listRevisions, normalizePublishResult, rollbackEndpoint, testScript, updateEndpoint } from './api/client'
import { configOf, applyPublishReceiptToState } from './publishedState'
import { endpointStamp } from './stamp'
import { testRequest } from './workflow'
import { effectiveRequestPath } from './endpointRoute'
import { formatCallAddress, isSuccessHttpStatus } from './open/call'
import { publishedRequestPath, requestCurl, requestExample, usableResponsePreview } from './publishedContract'
import type { Endpoint, EndpointInput } from './types'

afterEach(() => vi.unstubAllGlobals())
const input: EndpointInput = { name: 'route', pathMode: 'custom', path: '/staff/query', successHttpStatus: 201, method: 'POST', datasourceId: 'd', jsonExample: '{}', params: [], sql: 'SELECT 1', timeoutSec: 5, maxReturnRows: 10, maxAffectedRows: 1 }
const endpoint = (config = input): Endpoint => ({ ...config, id: 'e', appId: 'a', contentType: 'application/json', testStatus: 'untested', testedStamp: null, outputFields: [], lastTest: null, revisionId: 'draft-r2', revisionNumber: 2, rowVersion: 1, createdAt: '', updatedAt: '' })
const published = { revisionId: 'online-r1', revisionNumber: 1, method: 'POST' as const, path: '/old', contentType: 'application/json', jsonExample: '{}', params: [] }

describe('route configuration lifecycle', () => {
  it('preserves custom/201 on save, refresh, history and restore without publishing the draft', async () => {
    const ep = { ...endpoint(), published: true, publishedContract: published }
    const fetcher = vi.fn(async (url: string, init?: RequestInit) => {
      if (init?.method === 'PUT') expect(JSON.parse(String(init.body))).toMatchObject({ ...input, rowVersion: 1 })
      if (url.endsWith('/rollback')) expect(JSON.parse(String(init?.body))).toEqual({ revisionId: 'r2', rowVersion: 1 })
      const body = url.endsWith('/revisions') ? [{ revisionId: 'r2', revisionNumber: 2, ...input }] : ep
      return new Response(JSON.stringify(body), { status: 200 })
    })
    vi.stubGlobal('fetch', fetcher)
    const saved = await updateEndpoint('a', 'e', { ...input, rowVersion: 1 })
    const fresh = await getEndpoint('a', 'e')
    const restored = await rollbackEndpoint('a', 'e', { revisionId: 'r2', rowVersion: 1 })
    for (const value of [saved, fresh, restored]) {
      expect(configOf(value)).toMatchObject(input)
      expect(value.publishedContract).toMatchObject({ pathMode: 'prefixed', successHttpStatus: 200, revisionId: 'online-r1' })
      expect(testRequest(configOf(value), {})).toMatchObject({ pathMode: 'custom', path: '/staff/query', successHttpStatus: 201 })
    }
    expect((await listRevisions('a', 'e'))[0]).toMatchObject({ pathMode: 'custom', path: '/staff/query', successHttpStatus: 201, revisionNumber: 2 })
  })

  it('preserves old default stamps and marks mode/status changes dirty', () => {
    const { pathMode: _, successHttpStatus: __, ...legacy } = input
    expect(endpointStamp(legacy)).toBe(endpointStamp({ ...legacy, pathMode: 'prefixed', successHttpStatus: 200 }))
    expect(endpointStamp(legacy)).toBe(endpointStamp({ ...legacy, transport: 'https' }))
    expect(endpointStamp({ ...input, transport: 'https' })).toBe(endpointStamp({ ...input, transport: undefined }))
    expect(endpointStamp({ ...input, transport: 'https' })).toBe(endpointStamp({ ...input, transport: null as any }))
    expect(endpointStamp(input)).not.toBe(endpointStamp({ ...input, pathMode: 'prefixed' }))
    expect(endpointStamp(input)).not.toBe(endpointStamp({ ...input, successHttpStatus: 202 }))
    expect(endpointStamp(input)).not.toBe(endpointStamp({ ...input, transport: 'http' }))
    expect(endpointStamp(input)).not.toBe(endpointStamp({ ...input, transport: 'both' }))
  })

  it.each([204, 205, null, '201', 201.5, 199, 300])('blocks invalid status %s before save or test fetch', async (status) => {
    const fetcher = vi.fn()
    vi.stubGlobal('fetch', fetcher)
    const invalid = { ...input, rowVersion: 1, successHttpStatus: status } as unknown as EndpointInput
    await expect(createEndpoint('a', invalid)).rejects.toThrow()
    await expect(updateEndpoint('a', 'e', invalid as any)).rejects.toThrow()
    await expect(testScript('a', 'e', testRequest(invalid, {}))).rejects.toThrow()
    expect(fetcher).not.toHaveBeenCalled()
  })

  it('applies the published receipt to its own snapshot while preserving the current draft', () => {
    const draft = endpoint({ ...input, path: '/draft/new', successHttpStatus: 299 })
    const receipt = normalizePublishResult({ ok: true, blocked: false, pathMode: 'custom', successHttpStatus: 201, publishedRevisionId: 'online-r1', publishedContract: { ...published, path: '/staff/query' } })
    const applied = applyPublishReceiptToState(draft, receipt)
    expect(applied.path).toBe('/draft/new')
    expect(applied.successHttpStatus).toBe(299)
    expect(applied.publishedContract).toMatchObject({ pathMode: 'custom', successHttpStatus: 201 })
    expect(effectiveRequestPath('demo', applied.publishedContract!)).toBe('/staff/query')
    expect(formatCallAddress(null, 'demo', '/staff/query', 'POST', 'custom')).toBe('POST /staff/query')

    const receiptBoth = normalizePublishResult({
      ok: true,
      blocked: false,
      transport: 'both',
      callUrls: ['POST https://api.example.com/staff', 'POST http://127.0.0.1:18080/staff'],
      publishedRevisionId: 'online-r2',
      publishedContract: { ...published, path: '/staff/query', transport: 'both' },
    })
    const appliedBoth = applyPublishReceiptToState(draft, receiptBoth)
    expect(appliedBoth.transport).toBe('both')
    expect(appliedBoth.callUrls).toEqual(['POST https://api.example.com/staff', 'POST http://127.0.0.1:18080/staff'])
    expect(appliedBoth.publishedContract?.transport).toBe('both')
  })

  it('keeps explicit defaults in a published snapshot independent from outer route fields', () => {
    const receipt = normalizePublishResult({ ok: true, pathMode: 'custom', successHttpStatus: 201, publishedContract: { ...published, pathMode: 'prefixed', successHttpStatus: 200 } })
    expect(receipt.publishedContract).toMatchObject({ pathMode: 'prefixed', successHttpStatus: 200 })
  })
})

describe('published custom HTTP calls', () => {
  it('keeps published examples on the refreshed server URL when local app code is stale', () => {
    const contract = { ...published, requestPath: '/api/open/new-code/old' }
    expect(publishedRequestPath('old-code', contract)).toBe('/api/open/new-code/old')
    expect(publishedRequestPath('old-code', published, 'POST http://localhost:18080/api/open/new-code/old')).toBe('/api/open/new-code/old')
    expect(publishedRequestPath('old-code', published)).toBe('/api/open/old-code/old')
  })

  it.each([201, 202, 207, 299])('uses the same-origin custom URL and preserves real HTTP %s JSON', async (status) => {
    vi.stubGlobal('window', {})
    const json = '{"code":"0000","data":{"id":7}}'
    const fetcher = vi.fn(async (_url: string, _init?: RequestInit) => new Response(json, { status }))
    vi.stubGlobal('fetch', fetcher)
    const answer = await invokeOpen('/staff/query', { data: { id: 7 } })
    expect(fetcher.mock.calls[0]?.[0]).toBe('/staff/query')
    expect(answer).toMatchObject({ ok: true, status, text: json, data: { code: '0000', data: { id: 7 } } })
    expect(isSuccessHttpStatus(answer.status)).toBe(true)
    expect(isSuccessHttpStatus(400)).toBe(false)
  })

  it('renders the snapshot request path and shell-safe cURL without losing the JSON payload', () => {
    const contract = { ...published, path: '/staff/query', requestPath: '/staff/query', pathMode: 'custom' as const, successHttpStatus: 201, jsonExample: '{"name":"O\'Brien"}' }
    expect(requestExample(contract)).toContain('POST /staff/query')
    expect(requestCurl(contract, 'http://localhost:5173')).toContain("'http://localhost:5173/staff/query'")
    expect(requestCurl(contract)).toContain("O'\\''Brien")
    const result = { unreachable: false as const, committed: false, outcome: 'passed' as const, rolledBack: true, limitExceeded: null, statements: [], outputFields: [], revisionId: contract.revisionId, responsePreview: { status: 201, body: { id: 7 }, omitted: false } }
    expect(usableResponsePreview(result, { historical: false, draft: false, revisionId: contract.revisionId })).toEqual({ status: 201, body: { id: 7 } })
  })
})
