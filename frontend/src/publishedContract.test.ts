import { describe, expect, it } from 'vitest'
import { reactive } from 'vue'
import { contractPayload, requestExample, requestCurl, responseStructureExample, usableResponsePreview, samplePathConflicts, type PublishedContract } from './publishedContract'
import { callAddressOrigin } from './open/call'
import type { RealScriptTest } from './types'

const contract: PublishedContract = { revisionId: 'published-r1', method: 'POST', path: '/staff', contentType: 'application/json', jsonExample: '{"id":7}', params: [], responseShape: 'rows' }
const structure = (value: PublishedContract) => JSON.parse(responseStructureExample(value).split('\n').slice(1).join('\n'))

describe('published request examples', () => {
  it('uses only published example values, preserves JSON precedence, and never promotes defaults to examples', () => {
    expect(contractPayload({ ...contract, params: [
      { name: 'id', sourceKey: 'original', type: 'integer', required: true, exampleValue: 99 },
      { name: 'enabled', sourceKey: 'enabled', type: 'boolean', required: true, exampleValue: false },
      { name: 'limit', sourceKey: 'limit', type: 'integer', required: false, hasDefault: true, defaultValue: 20 },
    ] })).toEqual({ id: 7, enabled: false })
    const reactiveContract = reactive({ ...contract, params: [{ name: 'filter', sourceKey: 'filter', type: 'jsonb' as const, required: true, exampleValue: { enabled: true } }] })
    expect(contractPayload(reactiveContract)).toEqual({ id: 7, filter: { enabled: true } })
  })
  it('skips legacy null placeholders for nonnullable params but retains explicit nullable examples', () => {
    expect(contractPayload({ ...contract, jsonExample: '{}', params: [
      { name: 'required', sourceKey: 'required', type: 'string', required: true, exampleValue: null },
      { name: 'optional', sourceKey: 'optional', type: 'string', required: false, exampleValue: null },
      { name: 'strict', sourceKey: 'strict', type: 'string', required: false, nullable: false, exampleValue: null },
      { name: 'nullable', sourceKey: 'nullable', type: 'string', required: true, nullable: true, exampleValue: null },
    ] })).toEqual({ optional: null, nullable: null })
  })
  it('handles missing, malformed and nonobject examples without leaking unrelated state', () => {
    for (const jsonExample of ['', '{', 'null', '[]', '42']) expect(contractPayload({ ...contract, jsonExample })).toEqual({})
  })
  it('encodes GET values and emits POST JSON with the authoritative path and content type', () => {
    const get = requestExample({ ...contract, method: 'GET', path: '/published?fixed=yes', jsonExample: '{"name":"A B&中","ids":[1,2],"skip":null}' })
    expect(get).toBe('GET /published?fixed=yes&name=A+B%26%E4%B8%AD&ids=%5B1%2C2%5D')
    expect(requestExample({ ...contract, path: '/published-post' })).toBe('POST /published-post\nContent-Type: application/json\n\n{\n  "id": 7\n}')
  })
  it('generates data.state=X when only exampleValue and requestPath are configured (F6/A20)', () => {
    const ep = {
      ...contract,
      jsonExample: '',
      params: [
        { name: 'state', sourceKey: 'state', requestPath: 'data.state', type: 'string' as const, required: true, exampleValue: 'X' },
      ],
    }
    expect(contractPayload(ep)).toEqual({ data: { state: 'X' } })
    expect(requestExample(ep)).toBe('POST /staff\nContent-Type: application/json\n\n{\n  "data": {\n    "state": "X"\n  }\n}')
  })
  it('detects parent/overlapping conflicts during step-by-step exampleValue generation (Item 2 reproduction)', () => {
    const conflictContract: PublishedContract = {
      ...contract,
      jsonExample: '',
      params: [
        { name: 'data', sourceKey: 'data', requestPath: 'data', type: 'integer', required: true, exampleValue: 123 },
        { name: 'state', sourceKey: 'state', requestPath: 'data.state', type: 'string', required: true, exampleValue: 'X' },
      ],
    }
    const conflicts = samplePathConflicts(conflictContract)
    expect(conflicts.length).toBeGreaterThan(0)
    expect(conflicts[0]).toContain('不是对象')
  })
})

describe('verified response previews', () => {
  const result: RealScriptTest = { unreachable: false, outcome: 'passed', committed: false, rolledBack: true, limitExceeded: null, statements: [], outputFields: [], revisionId: 'published-r1', responsePreview: { status: 200, body: { actual: 7 }, omitted: false } }
  const context = { historical: false, draft: false, revisionId: 'published-r1' }
  it('returns only an actual successful preview for the exact current revision, including null bodies', () => {
    expect(usableResponsePreview(result, context)).toEqual({ status: 200, body: { actual: 7 } })
    expect(usableResponsePreview({ ...result, responsePreview: { status: 200, body: null, omitted: false } }, context)).toEqual({ status: 200, body: null })
  })
  it('rejects stale, historical, draft, missing, failed and omitted previews', () => {
    for (const patch of [{ revisionId: 'other' }, { revisionId: '' }, { revisionId: undefined }, { historical: true }, { draft: true }]) expect(usableResponsePreview(result, { ...context, ...patch })).toBeNull()
    expect(usableResponsePreview(null, context)).toBeNull()
    expect(usableResponsePreview({ ...result, outcome: 'failed' }, context)).toBeNull()
    expect(usableResponsePreview({ ...result, responsePreview: undefined }, context)).toBeNull()
    expect(usableResponsePreview({ ...result, responsePreview: { status: 200, body: null, omitted: true } }, context)).toBeNull()
    expect(usableResponsePreview({ unreachable: true, reason: 'offline', request: { method: 'POST', path: '/test', bodyFields: [] }, responseFields: [] }, context)).toBeNull()
  })
})

describe('published response structure examples', () => {
  it('labels placeholders and honors each response shape without claiming actual columns or values', () => {
    const row = { '<列名>': '<值；类型以实际执行结果为准>' }
    expect(responseStructureExample(contract)).toContain('结构示例，非实际响应')
    expect(structure(contract)).toEqual({ rows: [row] })
    expect(structure({ ...contract, responseShape: 'array' })).toEqual([row])
    expect(structure({ ...contract, responseShape: 'object' })).toEqual(row)
    expect(responseStructureExample({ ...contract, responseShape: 'object' })).toContain('无行时为 null')
  })
  it('fills custom placeholders with the shaped data and overrides only existing top-level code/message', () => {
    const value = structure({ ...contract, responseShape: 'array', responseTemplate: '{"code":"old","message":"old","items":{{items}},"nested":{"code":"leave"}}', successCode: 'S200', successMessage: '已完成' })
    expect(value.code).toBe('S200'); expect(value.message).toBe('已完成')
    expect(Array.isArray(value.items)).toBe(true); expect(value.nested.code).toBe('leave')
    expect(structure({ ...contract, responseTemplate: '{"items":{{data}}}', successCode: 'S200' })).not.toHaveProperty('code')
  })
  it('rejects invalid JSON or quoted placeholders instead of displaying invented successful response bodies', () => {
    for (const responseTemplate of ['{"items":"{{data}}"}', '{"items":{{data}},}', '{"a":{{a}},"b":{{b}}}']) {
      expect(responseStructureExample({ ...contract, responseTemplate })).toContain('无法生成结构示例')
    }
  })
  it('shows the authoritative encoding and applies renderer defaults only to template codes', () => {
    const value = { ...contract, responseEncoding: 'structured' as const, responseTemplate: '{"code":"old","message":"old","result":{{data}}}' }
    expect(responseStructureExample(value)).toContain('编码 structured')
    expect(structure(value).code).toBe('0000'); expect(structure(value).message).toBe('成功')
    expect(structure({ ...contract, successCode: 'anything' })).not.toHaveProperty('code')
  })
})

describe('requestCurl origin resolution', () => {
  it('formats curl with authoritative https origin resolved from call address', () => {
    const origin = callAddressOrigin('POST https://api.example.com:18443/api/open/a/b')
    expect(origin).toBe('https://api.example.com:18443')
    const curl = requestCurl(contract, origin ?? '')
    expect(curl).toContain("curl -X POST 'https://api.example.com:18443/staff'")
  })

  it('falls back to empty/default origin when call address has no origin', () => {
    const origin = callAddressOrigin('POST /api/open/a/b') ?? ''
    const curl = requestCurl(contract, origin)
    expect(curl).toContain("curl -X POST '/staff'")
  })
})
