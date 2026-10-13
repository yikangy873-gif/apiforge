import { describe, it, expect } from 'vitest'
import {
  normalizeRequestPath,
  validateRequestPath,
  readPathValue,
  setPathValue,
  deletePathValue,
  buildExamplePayload,
  extractNestedParamCandidates,
} from './requestPath'
import type { ParamRow } from '../types'

describe('requestPath pure function tests (F1)', () => {
  it('reads data.state=X correctly without top-level fallback', () => {
    // 正常嵌套读取
    const body1 = { data: { state: 'X' } }
    const res1 = readPathValue(body1, 'data.state', 'state')
    expect(res1).toEqual({ present: true, value: 'X' })

    // 顶层也有 state=Y 时，只读 data.state=X，不回退
    const body2 = { state: 'Y', data: { state: 'X' } }
    const res2 = readPathValue(body2, 'data.state', 'state')
    expect(res2).toEqual({ present: true, value: 'X' })

    // 旧 flat 请求：未设置 requestPath 时按 name 读取顶层
    const body3 = { state: 'Z' }
    const res3 = readPathValue(body3, null, 'state')
    expect(res3).toEqual({ present: true, value: 'Z' })
    const res3b = readPathValue(body3, '', 'state')
    expect(res3b).toEqual({ present: true, value: 'Z' })
  })

  it('handles missing keys and empty objects', () => {
    // 缺失 data
    const res1 = readPathValue({}, 'data.state', 'state')
    expect(res1).toEqual({ present: false })

    // data 为空对象但缺 state
    const res2 = readPathValue({ data: {} }, 'data.state', 'state')
    expect(res2).toEqual({ present: false })

    // 只有顶层，但配置了路径
    const res3 = readPathValue({ state: 'X' }, 'data.state', 'state')
    expect(res3).toEqual({ present: false })
  })

  it('detects parent node structure errors without masking', () => {
    // data 为 null
    const res1 = readPathValue({ data: null }, 'data.state', 'state')
    expect(res1.present).toBe(false)
    expect(res1.structureError).toContain('不是对象')

    // data 为数组
    const res2 = readPathValue({ data: ['item'] }, 'data.state', 'state')
    expect(res2.present).toBe(false)
    expect(res2.structureError).toContain('不是对象')

    // data 为标量
    const res3 = readPathValue({ data: 'string_val' }, 'data.state', 'state')
    expect(res3.present).toBe(false)
    expect(res3.structureError).toContain('不是对象')
  })

  it('retains sibling fields like data.other during set and delete', () => {
    const payload: Record<string, unknown> = {
      data: {
        other: 42,
      },
    }

    // 设置 data.state
    const setRes = setPathValue(payload, 'data.state', 'state', 'X')
    expect(setRes.ok).toBe(true)
    expect(payload).toEqual({
      data: {
        other: 42,
        state: 'X',
      },
    })

    // 删除 data.state 保留 data.other
    const delRes = deletePathValue(payload, 'data.state', 'state')
    expect(delRes.ok).toBe(true)
    expect(payload).toEqual({
      data: {
        other: 42,
      },
    })
  })

  it('rejects writing when parent node has structure conflict', () => {
    const payload: Record<string, unknown> = {
      data: 'scalar',
    }

    // 不能覆盖非对象父节点
    const setRes = setPathValue(payload, 'data.state', 'state', 'X')
    expect(setRes.ok).toBe(false)
    expect(setRes.error).toContain('无法写入')
    expect(payload.data).toBe('scalar')
  })

  it('prevents prototype pollution on special keys like __proto__', () => {
    const payload: Record<string, unknown> = {}
    setPathValue(payload, 'data.__proto__', 'polluted', { evil: true })
    // 不影响全局 Object 原型
    expect(({} as any).evil).toBeUndefined()
  })

  it('builds nested example payloads', () => {
    const params: ParamRow[] = [
      {
        name: 'state',
        sourceKey: 'state',
        requestPath: 'data.state',
        type: 'string',
        required: true,
        exampleValue: 'X',
      },
      {
        name: 'other',
        sourceKey: 'other',
        requestPath: 'data.other',
        type: 'number',
        required: false,
        exampleValue: 100,
      },
      {
        name: 'id',
        sourceKey: 'id',
        requestPath: null,
        type: 'integer',
        required: true,
        exampleValue: 1,
      },
    ]

    const { payload, conflicts } = buildExamplePayload(params)
    expect(conflicts).toHaveLength(0)
    expect(payload).toEqual({
      id: 1,
      data: {
        state: 'X',
        other: 100,
      },
    })
  })

  it('validates requestPath grammar and restrictions', () => {
    // 合法
    expect(validateRequestPath('data.state')).toBeNull()
    expect(validateRequestPath('a_1.b_2.c_3')).toBeNull()
    expect(validateRequestPath(null)).toBeNull()
    expect(validateRequestPath('')).toBeNull()

    // GET 不支持
    expect(validateRequestPath('data.state', 'GET')).toContain('GET 请求不支持')

    // 非法字符
    expect(validateRequestPath('$.data.state')).toContain('仅支持字母、数字、下划线及点分层级')
    expect(validateRequestPath('data[0].state')).toContain('仅支持字母、数字、下划线及点分层级')
    expect(validateRequestPath('data..state')).toContain('段名不能为空')
    expect(validateRequestPath('.data.state')).toContain('段名不能为空')
    expect(validateRequestPath('data.state.')).toContain('段名不能为空')
    expect(validateRequestPath('1data.state')).toContain('须以字母或下划线开头')
  })

  it('extracts nested param candidates for JSON import', () => {
    const raw = {
      id: 1,
      data: {
        state: 'active',
        tags: ['a', 'b'],
      },
    }

    const candidates = extractNestedParamCandidates(raw)
    expect(candidates).toEqual([
      { name: 'id', requestPath: null, value: 1 },
      { name: 'state', requestPath: 'data.state', value: 'active' },
      { name: 'tags', requestPath: 'data.tags', value: ['a', 'b'] },
    ])
  })
})
