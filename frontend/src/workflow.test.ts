import { describe, expect, it } from 'vitest'
import { endpointStamp } from './stamp'
import { savedTestIsCurrent } from './workflow'
import { mergeParams, validatePayload } from './json/params'
import type { EndpointInput, ParamRow } from './types'
const input: EndpointInput = { name: 'Query', path: '/query', method: 'POST', datasourceId: 'ds', jsonExample: '', params: [], sql: 'SELECT 1 AS id', timeoutSec: 5, maxReturnRows: 100, maxAffectedRows: 1, responseShape: 'rows', responseTemplate: '', successCode: '0000', successMessage: '成功', failureCode: '9999', failureMessage: '失败' }
it('does not offer publication for historical proof invalidated by source changes', () => {
  const proof = { testStatus: 'passed' as const, revisionId: 'r1', testedRevisionId: 'r1' }
  expect(savedTestIsCurrent({ ...proof, testCurrent: false })).toBe(false)
  expect(savedTestIsCurrent({ ...proof, testCurrent: true })).toBe(true)
  expect(savedTestIsCurrent({ ...proof, revisionId: 'r2', testCurrent: true })).toBe(false)
})
it('follows the server publishBlock when the response carries it', () => {
  const proof = { testStatus: 'passed' as const, revisionId: 'r1', testedRevisionId: 'r1', testCurrent: true }
  expect(savedTestIsCurrent({ ...proof, publishBlock: null })).toBe(true)
  expect(savedTestIsCurrent({ ...proof, publishBlock: { code: 'TEST_DATASOURCE_CHANGED', message: '数据源配置已变化，请重新测试后发布。' } })).toBe(false)
  expect(savedTestIsCurrent({ testStatus: 'untested', revisionId: 'r1', testedRevisionId: null, publishBlock: null })).toBe(true)
})
describe('saved configuration identity', () => {
  it.each(['name', 'responseShape', 'responseTemplate', 'successCode', 'successMessage', 'failureCode', 'failureMessage'] as const)('%s participates in dirty detection', key => {
    expect(endpointStamp({ ...input, [key]: 'changed' })).not.toBe(endpointStamp(input))
  })
  it.each([
    ['transport', 'http'], ['pathMode', 'custom'], ['successHttpStatus', 201], ['jsonExample', '{"a":1}'],
    ['datasourceId', 'ds-2'], ['sql', 'SELECT 2'], ['timeoutSec', 9], ['maxReturnRows', 9], ['maxAffectedRows', 9],
    ['responseEncoding', 'structured'], ['responseScript', 'return [:]'], ['mode', 'workflow'],
    ['selectedTables', [{ schema: 'public', name: 't' }]],
  ] as const)('%s participates in dirty detection', (key, value) => {
    expect(endpointStamp({ ...input, [key]: value })).not.toBe(endpointStamp(input))
  })
  it('testInput is tracked separately from configuration changes', () => {
    expect(endpointStamp({ ...input, testInput: { payload: { a: 1 }, headers: {}, query: {} } })).toBe(endpointStamp(input))
  })
  it('rowVersion is transport metadata, not a user change', () => {
    expect(endpointStamp({ ...input, rowVersion: 8 })).toBe(endpointStamp({ ...input, rowVersion: 7 }))
  })
})
describe('explicit JSON import', () => {
  const old: ParamRow[] = [{ name: 'actualKey', sourceKey: 'originalKey', type: 'integer', required: false }]
  it('merges imports without deleting omitted parameters or user settings', () => {
    const imported: ParamRow[] = [{ name: 'other', sourceKey: 'other', type: 'boolean', required: true }]
    expect(mergeParams(old, imported)).toEqual([...old, ...imported])
    expect(mergeParams(old, [])).toEqual(old)
  })
  it('uses request name to match, sourceKey is provenance', () => {
    expect(mergeParams(old, [{ name: 'actualKey', sourceKey: 'actualKey', type: 'string', required: true }])).toEqual(old)
  })
  it('accepts null for optional legacy parameters', () => {
    expect(validatePayload('{"actualKey":null}', old)).toEqual([])
    expect(validatePayload('{"originalKey":42}', [{ ...old[0], required: true }])).toEqual(['缺少必填字段 actualKey'])
  })
})

import { reconcileSqlParams, applyExampleImport, resultIsCurrent, saveThenTest, testRequest } from './workflow'
describe('SQL parameters and import staging', () => {
  it('adds binds once and retains removed parameters with their settings', () => {
    const old: ParamRow[] = [{ name: 'id', sourceKey: 'original', type: 'integer', required: false }]
    expect(reconcileSqlParams(old, 'SELECT :id::numeric, :next, :next, $$:ignored$$')).toEqual([
      ...old, { name: 'next', sourceKey: 'next', type: 'string', required: true, typeConfirmed: false },
    ])
    expect(reconcileSqlParams(old, '')).toEqual(old)
  })
  it('extends an untouched provisional SQL bind while typing without accumulating prefixes', () => {
    let params: ParamRow[] = []
    let previousSql = 'SELECT '
    for (const suffix of [':', ':s', ':st', ':sta', ':staff', ':staffId']) {
      const sql = `SELECT ${suffix}`
      params = reconcileSqlParams(params, sql, previousSql)
      previousSql = sql
    }
    expect(params).toEqual([{ name: 'staffId', sourceKey: 'staffId', type: 'string', required: true, typeConfirmed: false }])
  })
  it('preserves confirmed, imported, modified and value-bearing parameters when a SQL name grows', () => {
    const provisional: ParamRow = { name: 'id', sourceKey: 'id', type: 'string', required: true, typeConfirmed: false }
    for (const row of [{ ...provisional, typeConfirmed: true }, { ...provisional, typeConfirmed: undefined }, { ...provisional, required: false }, { ...provisional, sourceKey: 'original' }, { ...provisional, type: 'integer' as const }]) {
      expect(reconcileSqlParams([row], 'SELECT :ids', 'SELECT :id').map(p => p.name)).toEqual(['id', 'ids'])
    }
    expect(reconcileSqlParams([provisional], 'SELECT :ids', 'SELECT :id', ['id']).map(p => p.name)).toEqual(['id', 'ids'])
  })
  it('keeps removed binds and still-used names, and does not rename on unrelated edits', () => {
    const provisional: ParamRow = { name: 'id', sourceKey: 'id', type: 'string', required: true, typeConfirmed: false }
    expect(reconcileSqlParams([provisional], 'SELECT 1', 'SELECT :id')).toEqual([provisional])
    expect(reconcileSqlParams([provisional], 'SELECT :ids, :id', 'SELECT :id, :id').map(p => p.name)).toEqual(['id', 'ids'])
    expect(reconcileSqlParams([provisional], 'SELECT :ids, 2', 'SELECT :id, 1').map(p => p.name)).toEqual(['id', 'ids'])
    expect(reconcileSqlParams([provisional], 'SELECT :id2::numeric', 'SELECT :id::numeric').map(p => p.name)).toEqual(['id2'])
  })
  it('invalid, partial, empty import cannot erase parameters or test values', () => {
    const old: ParamRow[] = [{ name: 'id', sourceKey: 'id', type: 'integer', required: true }]
    for (const draft of ['', '{', '[]']) expect(applyExampleImport(old, '{"id":9}', draft)).toBeNull()
    expect(applyExampleImport(old, '{"id":9}', '{"id":2,"new":true}')).toEqual({
      params: [...old, { name: 'new', sourceKey: 'new', type: 'boolean', required: true }],
      payload: '{\n  "id": 9,\n  "new": true\n}',
    })
  })
})
describe('request snapshots', () => {
  it('old or unsaved request cannot provide current saved proof', () => {
    const stamp = endpointStamp(input)
    expect(resultIsCurrent(stamp, stamp, stamp, 'r1', 'r1')).toBe(true)
    expect(resultIsCurrent(stamp, 'edit', stamp, 'r1', 'r1')).toBe(false)
    expect(resultIsCurrent('edit', 'edit', stamp, 'r1', 'r1')).toBe(false)
    expect(resultIsCurrent(stamp, stamp, stamp, 'r1', 'r2')).toBe(false)
  })
  it('save-and-test awaits the saved ID/revision and tests the sent snapshot once', async () => {
    const events: string[] = []
    const edited = { ...input }
    const result = await saveThenTest(edited, { id: 1 }, async sent => {
      events.push('save'); edited.sql = 'SELECT 3';
      expect(sent.sql).toBe(input.sql)
      return { id: 'new-id', revisionId: 'r2' }
    }, async (saved, sent, payload) => {
      events.push(`test:${saved.id}:${saved.revisionId}`)
      expect(sent.sql).toBe(input.sql)
      expect(payload).toEqual({ id: 1 })
      return 'ok'
    })
    expect(events).toEqual(['save', 'test:new-id:r2'])
    expect(result).toBe('ok')
  })
  it('does not test after save failure or cancellation', async () => {
    let count = 0
    await expect(saveThenTest(input, {}, async () => { throw new Error('409') }, async () => { count++; return '' })).rejects.toThrow('409')
    expect(await saveThenTest(input, {}, async () => null, async () => { count++; return '' })).toBeNull()
    expect(count).toBe(0)
  })
  it('test includes current response configuration', () => {
    const body = testRequest(input, { id: 5 })
    expect(body.responseShape).toBe('rows')
    expect(body.responseTemplate).toBe('')
    expect(body.successCode).toBe('0000')
    expect(body.payload).toEqual({ id: 5 })
  })
})

describe('advanced persisted contract', () => {
  const typed = { ...input, params: [{ name: 'id', sourceKey: 'id', type: 'integer' as const, required: false }] }
  it('tracks advanced defaults and response encoding in dirty state', () => {
    expect(endpointStamp({ ...typed, responseEncoding: 'structured' })).not.toBe(endpointStamp(typed))
    expect(endpointStamp({ ...typed, params: [{ ...typed.params[0], description: 'record ID' }] })).not.toBe(endpointStamp(typed))
    expect(endpointStamp({ ...typed, params: [{ ...typed.params[0], nullable: false, hasDefault: true, defaultValue: 8 }] })).not.toBe(endpointStamp(typed))
  })
  it('sends response encoding to tests', () => { expect(testRequest({ ...input, responseEncoding: 'structured' }, {}).responseEncoding).toBe('structured') })
})

import { fillExampleValues, fillExampleResult } from './workflow'
it('explicit example fill preserves entered values and never substitutes defaults', () => {
  const rows = [
    { name: 'id', sourceKey: 'id', type: 'integer' as const, required: false, exampleValue: 4 },
    { name: 'new', sourceKey: 'new', type: 'integer' as const, required: false, exampleValue: 5 },
    { name: 'defaultOnly', sourceKey: 'defaultOnly', type: 'integer' as const, required: false, hasDefault: true, defaultValue: 6 },
  ]
  expect(fillExampleValues({ id: 9 }, rows)).toEqual({ id: 9, new: 5 })
})
it('example fill skips legacy null placeholders for non-nullable parameters', () => {
  expect(fillExampleValues({}, [
    { name: 'required', sourceKey: 'required', type: 'integer', required: true, exampleValue: null },
    { name: 'explicit', sourceKey: 'explicit', type: 'integer', required: false, nullable: false, exampleValue: null },
    { name: 'nullable', sourceKey: 'nullable', type: 'integer', required: false, nullable: true, exampleValue: null },
  ])).toEqual({ nullable: null })
})
it('example fill preserves a valid __proto__ request key as an own property', () => {
  const result = fillExampleValues({}, [{ name: '__proto__', sourceKey: '__proto__', type: 'jsonb', required: true, exampleValue: { safe: 1 } }])
  expect(Object.hasOwn(result, '__proto__')).toBe(true)
  expect(Object.getPrototypeOf(result)).toBe(Object.prototype)
  expect(JSON.stringify(result)).toBe('{"__proto__":{"safe":1}}')
})

it('fillExampleValues supports requestPath and preserves sibling fields', () => {
  const params: ParamRow[] = [
    { name: 'state', sourceKey: 'state', requestPath: 'data.state', type: 'string', required: true, exampleValue: 'X' },
  ]
  const filled = fillExampleValues({ data: { other: 123 } }, params)
  expect(filled).toEqual({
    data: {
      other: 123,
      state: 'X',
    },
  })
})

it('applyExampleImport with expandNested imports nested candidate paths and retains siblings', () => {
  const params: ParamRow[] = [
    { name: 'id', sourceKey: 'id', type: 'integer', required: true },
  ]
  const imported = applyExampleImport(params, '{"data":{"other":1}}', '{"data":{"state":"X"}}', { expandNested: true })
  expect(imported).not.toBeNull()
  expect(imported!.params.some(p => p.name === 'state' && p.requestPath === 'data.state')).toBe(true)
  expect(JSON.parse(imported!.payload)).toEqual({
    data: {
      state: 'X',
      other: 1,
    },
  })
})

import { deepMergeObjects } from './workflow'

describe('deepMergeObjects safe own key handling (Item 4 reproduction)', () => {
  it('preserves __proto__ as an own property without prototype mutation or property loss', () => {
    const target = {}
    Object.defineProperty(target, '__proto__', { value: { a: 1 }, enumerable: true, writable: true, configurable: true })
    const source = {}
    Object.defineProperty(source, '__proto__', { value: { b: 2 }, enumerable: true, writable: true, configurable: true })
    const merged = deepMergeObjects(target, source)
    expect(Object.hasOwn(merged, '__proto__')).toBe(true)
    expect(Object.getOwnPropertyDescriptor(merged, '__proto__')?.enumerable).toBe(true)
    expect(Object.getPrototypeOf(merged)).toBe(Object.prototype)
    expect((merged as any).__proto__).toEqual({ a: 1, b: 2 })
    expect(JSON.stringify(merged)).toBe('{"__proto__":{"a":1,"b":2}}')
  })

  it('preserves constructor as an own property without reading Object.prototype.constructor', () => {
    const target = { a: 1 }
    const source = JSON.parse('{"constructor": {"role": "admin"}}')
    const merged = deepMergeObjects(target, source)
    expect(Object.hasOwn(merged, 'constructor')).toBe(true)
    expect((merged as any).constructor).toEqual({ role: 'admin' })
  })

  it('preserves prototype as an own property', () => {
    const target = { a: 1 }
    const source = JSON.parse('{"prototype": {"v": 42}}')
    const merged = deepMergeObjects(target, source)
    expect(Object.hasOwn(merged, 'prototype')).toBe(true)
    expect((merged as any).prototype).toEqual({ v: 42 })
  })
})

describe('fillExampleResult conflict reporting (Item 2 reproduction)', () => {
  it('surfaces conflicts when example values have overlapping structural conflicts', () => {
    const params: ParamRow[] = [
      { name: 'data', sourceKey: 'data', requestPath: 'data', type: 'integer', required: true, exampleValue: 123 },
      { name: 'state', sourceKey: 'state', requestPath: 'data.state', type: 'string', required: true, exampleValue: 'X' },
    ]
    const res = fillExampleResult({}, params)
    expect(res.conflicts).toBeDefined()
    expect(res.conflicts.length).toBeGreaterThan(0)
    expect(res.conflicts[0]).toContain('不是对象')
  })
})


describe('fillExampleValues business key preservation (Defect reproduction)', () => {
  it('preserves user business field named "conflicts" without metadata overwrite or json omission', () => {
    const params: ParamRow[] = [
      { name: 'state', sourceKey: 'state', requestPath: 'data.state', type: 'string', required: true, exampleValue: 'X' },
    ]
    const input = { conflicts: 'keep_this_business_value', other: 1 }
    const result = fillExampleValues(input, params)
    expect(Object.prototype.propertyIsEnumerable.call(result, 'conflicts')).toBe(true)
    expect(result.conflicts).toBe('keep_this_business_value')
    expect(JSON.parse(JSON.stringify(result)).conflicts).toBe('keep_this_business_value')
  })
})
