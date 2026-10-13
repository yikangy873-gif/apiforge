import { describe, expect, it } from 'vitest'
import { parseExample, validatePayload, paramNameError, paramContractErrors, mergeParams } from './params'
import type { ParamRow } from '../types'
const p = (patch: Partial<ParamRow> = {}): ParamRow => ({ name: 'id', sourceKey: 'id', type: 'integer', required: false, ...patch })
describe('explicit nullable/default contract', () => {
  it('required fields can permit explicit null but still require a key', () => {
    expect(validatePayload('{"id":null}', [p({ required: true, nullable: true })])).toEqual([])
    expect(validatePayload('{}', [p({ required: true, nullable: true })])).toEqual(['缺少必填字段 id'])
  })
  it('optional non-nullable fields reject null and allow omission with a default', () => {
    expect(validatePayload('{"id":null}', [p({ nullable: false, hasDefault: true, defaultValue: 3 })])).toEqual(['字段 id 不能为空'])
    expect(validatePayload('{}', [p({ nullable: false, hasDefault: true, defaultValue: 3 })])).toEqual([])
  })
  it('rejects contradictory or invalid default contracts', () => {
    expect(paramContractErrors([p({ required: true, hasDefault: true, defaultValue: 1 })], 'POST').length).toBeGreaterThan(0)
    expect(paramContractErrors([p({ nullable: false })], 'POST').length).toBeGreaterThan(0)
    expect(paramContractErrors([p({ hasDefault: true, defaultValue: 'bad' })], 'POST').length).toBeGreaterThan(0)
  })
})
describe('typed PostgreSQL parameters', () => {
  it('validates scalar arrays without null or nested entries', () => {
    const a = p({ type: 'array', itemType: 'integer' })
    expect(validatePayload('{"id":[1,2]}', [a])).toEqual([])
    for (const payload of ['{"id":[1,null]}', '{"id":[[1]]}', '{"id":["1"]}']) expect(validatePayload(payload, [a]).length).toBeGreaterThan(0)
  })
  it('accepts object/array JSONB but rejects scalars', () => {
    const j = p({ type: 'jsonb' })
    expect(validatePayload('{"id":{"nested":[1]}}', [j])).toEqual([])
    expect(validatePayload('{"id":[]}', [j])).toEqual([])
    expect(validatePayload('{"id":"text"}', [j]).length).toBeGreaterThan(0)
    expect(paramContractErrors([j], 'GET').length).toBeGreaterThan(0)
  })
  it('JSON import can preview array and nested object fields without dropping them', () => {
    const parsed = parseExample('{"ids":[1,2],"filter":{"active":true}}')
    expect(parsed.nestedKeys).toEqual([])
    expect(parsed.params.map(x => [x.name, x.type, x.itemType])).toEqual([['ids', 'array', 'integer'], ['filter', 'jsonb', undefined]])
  })
  it('parameter names share server 63-character bound', () => {
    expect(paramNameError([p({ name: 'a'.repeat(63) })])).toEqual([])
    expect(paramNameError([p({ name: 'a'.repeat(64) })]).length).toBeGreaterThan(0)
  })
})
it('JSON evidence resolves an unconfirmed SQL type without replacing user required settings', () => {
  const provisional = p({ type: 'string', typeConfirmed: false, required: false })
  const imported = parseExample('{"id":4}').params
  expect(mergeParams([provisional], imported)).toEqual([{ ...provisional, type: 'integer', typeConfirmed: true }])
})
it('GET tests do not accept explicit null that a real query cannot carry', () => {
  expect(validatePayload('{"id":null}', [p({ required: true, nullable: true })], 'GET')).toEqual(['GET 查询参数 id 无法表达 null，请省略该字段或使用 POST'])
  expect(validatePayload('{}', [p({ nullable: true })], 'GET')).toEqual([])
})

import { paramImportPreview, parameterIssues } from './params'
it('import preview differentiates new, retained and conflicting fields including array element types', () => {
  const previous = [p(), p({ name: 'ids', sourceKey: 'ids', type: 'array', itemType: 'integer' })]
  const incoming = [p(), p({ name: 'ids', sourceKey: 'ids', type: 'array', itemType: 'string' }), p({ name: 'added', sourceKey: 'added' })]
  expect(paramImportPreview(previous, incoming).map(r => [r.name, r.status])).toEqual([['id', 'retained'], ['ids', 'conflict'], ['added', 'new']])
  expect(mergeParams(previous, incoming)[1]?.itemType).toBe('integer')
})
it('row issues identify duplicates, unknown types and contradictory parameter contracts', () => {
  const issues = parameterIssues([p({ name: 'dup' }), p({ name: 'dup' }), p({ name: 'unset', typeConfirmed: false }), p({ name: 'bad', required: true, hasDefault: true, defaultValue: 1 })], 'POST')
  expect(issues[0].join(' ')).toContain('重复')
  expect(issues[1].join(' ')).toContain('重复')
  expect(issues[2].join(' ')).toContain('类型')
  expect(issues[3].join(' ')).toContain('默认值')
})

describe('requestPath validation and payload extraction in params', () => {
  const nested = p({ name: 'state', sourceKey: 'state', requestPath: 'data.state', type: 'string', required: true })

  it('validates nested payload by requestPath and ignores top-level', () => {
    expect(validatePayload('{"data":{"state":"X"}}', [nested])).toEqual([])
    expect(validatePayload('{"state":"Y","data":{"state":"X"}}', [nested])).toEqual([])
  })

  it('reports missing required leaf with requestPath explanation', () => {
    const errs1 = validatePayload('{"state":"X"}', [nested])
    expect(errs1).toEqual(['缺少必填字段 state（路径 data.state）'])

    const errs2 = validatePayload('{"data":{}}', [nested])
    expect(errs2).toEqual(['缺少必填字段 state（路径 data.state）'])

    const errs3 = validatePayload('{}', [nested])
    expect(errs3).toEqual(['缺少必填字段 state（路径 data.state）'])
  })

  it('reports structure error when parent node is null, array, or scalar', () => {
    const errsNull = validatePayload('{"data":null}', [nested])
    expect(errsNull[0]).toContain('请求结构错误')
    expect(errsNull[0]).toContain('data.state')

    const errsArr = validatePayload('{"data":[]}', [nested])
    expect(errsArr[0]).toContain('请求结构错误')

    const errsStr = validatePayload('{"data":"scalar"}', [nested])
    expect(errsStr[0]).toContain('请求结构错误')
  })

  it('validates leaf type and explicit null', () => {
    expect(validatePayload('{"data":{"state":1}}', [nested])).toEqual(['字段 state（路径 data.state） 应为文本'])
    expect(validatePayload('{"data":{"state":null}}', [nested])).toEqual(['字段 state（路径 data.state） 不能为空'])
    const nullableNested = p({ name: 'state', requestPath: 'data.state', type: 'string', required: true, nullable: true })
    expect(validatePayload('{"data":{"state":null}}', [nullableNested])).toEqual([])
  })

  it('flags requestPath errors in contract definitions', () => {
    expect(paramContractErrors([p({ requestPath: 'data.state' })], 'GET')[0]).toContain('GET 请求不支持')
    expect(paramContractErrors([p({ requestPath: '$.data.state' })], 'POST')[0]).toContain('仅支持字母、数字、下划线')
    expect(paramContractErrors([p({ requestPath: 'data..state' })], 'POST')[0]).toContain('段名不能为空')
  })

  it('parses nested example into both JSONB and expanded param candidates', () => {
    const parsed = parseExample('{"data":{"state":"X"}}')
    expect(parsed.params[0].name).toBe('data')
    expect(parsed.params[0].type).toBe('jsonb')
    expect(parsed.expandedParams[0].name).toBe('state')
    expect(parsed.expandedParams[0].requestPath).toBe('data.state')
    expect(parsed.expandedParams[0].type).toBe('string')
  })

  it('detects duplicate leaf names among expanded candidates', () => {
    const parsed = parseExample('{"data":{"state":"X"},"filter":{"state":"Y"}}')
    expect(parsed.duplicateLeafNames).toContain('state')
  })
})
