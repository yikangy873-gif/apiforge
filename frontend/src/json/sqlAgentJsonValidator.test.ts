import { describe, it, expect } from 'vitest'
import { validateRequestJson, validateResponseJson } from './sqlAgentJsonValidator'

describe('sqlAgentJsonValidator', () => {
  describe('validateRequestJson', () => {
    it('accepts empty or whitespace input as valid (means not provided)', () => {
      expect(validateRequestJson('')).toEqual({ valid: true })
      expect(validateRequestJson('   \n\t ')).toEqual({ valid: true })
    })

    it('accepts valid request object', () => {
      const res = validateRequestJson('{"staffName": "XX"}')
      expect(res.valid).toBe(true)
    })

    it('accepts valid nested request object for dotted paths', () => {
      const res = validateRequestJson('{"data": {"staffName": "XX", "role": "admin"}}')
      expect(res.valid).toBe(true)
    })

    it('preserves large integer representation without floating-point truncation', () => {
      const json = '{"staffId": 9007199254740993123456789}'
      const res = validateRequestJson(json)
      expect(res.valid).toBe(true)
    })

    it('rejects top-level array in request', () => {
      const res = validateRequestJson('[{"staffName": "XX"}]')
      expect(res.valid).toBe(false)
      expect(res.error).toContain('请求示例必须是 JSON 对象')
    })

    it('rejects array field in request parameters', () => {
      const res = validateRequestJson('{"ids": [1, 2, 3]}')
      expect(res.valid).toBe(false)
      expect(res.error).toContain('使用数组；当前仅支持标量参数')
    })

    it('rejects duplicate keys in object', () => {
      const res = validateRequestJson('{"name": "a", "name": "b"}')
      expect(res.valid).toBe(false)
      expect(res.error).toContain('重复的键: "name"')
    })

    it('rejects forbidden prototype/constructor keys', () => {
      expect(validateRequestJson('{"__proto__": {}}').valid).toBe(false)
      expect(validateRequestJson('{"prototype": 1}').valid).toBe(false)
      expect(validateRequestJson('{"constructor": "bad"}').valid).toBe(false)
    })

    it('rejects illegal segment in request key', () => {
      // Must match [A-Za-z_][A-Za-z0-9_]{0,62}
      expect(validateRequestJson('{"1key": 1}').valid).toBe(false)
      expect(validateRequestJson('{"key-name": 1}').valid).toBe(false)
      expect(validateRequestJson('{"key.name": 1}').valid).toBe(false)
      expect(validateRequestJson('{"_valid123": 1}').valid).toBe(true)
    })

    it('rejects dotted request paths exceeding 512 characters', () => {
      const keySegment = 'a'.repeat(60)
      // 9 segments * 60 + 8 dots = 548 > 512
      let nested = '{"val": 1}'
      for (let i = 0; i < 9; i++) {
        nested = `{"${keySegment}": ${nested}}`
      }
      const res = validateRequestJson(nested)
      expect(res.valid).toBe(false)
      expect(res.error).toContain('点分对象路径')
    })

    it('rejects trailing non-whitespace characters or multiple root values', () => {
      const res = validateRequestJson('{"a": 1} {"b": 2}')
      expect(res.valid).toBe(false)
      expect(res.error).toContain('尾随无效字符')
    })

    it('rejects invalid JSON syntax', () => {
      expect(validateRequestJson('{"a": 1,}').valid).toBe(false)
      expect(validateRequestJson('{a: 1}').valid).toBe(false)
      expect(validateRequestJson('{"a": undefined}').valid).toBe(false)
    })

    it('accepts container depth of 16 and rejects container depth of 17', () => {
      // 16 container levels: root object + 15 nested objects + leaf scalar
      let level16 = '{"leaf": 1}'
      for (let i = 0; i < 15; i++) {
        level16 = `{"n${i}": ${level16}}`
      }
      expect(validateRequestJson(level16).valid).toBe(true)

      // 17 container levels: root object + 16 nested objects
      let level17 = '{"leaf": 1}'
      for (let i = 0; i < 16; i++) {
        level17 = `{"n${i}": ${level17}}`
      }
      const res17 = validateRequestJson(level17)
      expect(res17.valid).toBe(false)
      expect(res17.error).toContain('最多嵌套 16 层')
    })

    it('rejects size > 16 KiB on raw string including surrounding whitespace', () => {
      // '{"id":1}' is 8 bytes. Adding 16377 spaces = 16385 bytes (> 16384 bytes limit)
      const oversized = '{"id":1}' + ' '.repeat(16377)
      const res = validateRequestJson(oversized)
      expect(res.valid).toBe(false)
      expect(res.error).toContain('16 KiB 限制')

      // Exactly 16384 bytes should be accepted
      const exactly16k = '{"id":1}' + ' '.repeat(16376)
      expect(validateRequestJson(exactly16k).valid).toBe(true)
    })
  })

  describe('validateResponseJson', () => {
    it('accepts empty input as valid', () => {
      expect(validateResponseJson('')).toEqual({ valid: true })
      expect(validateResponseJson('   \t\n ')).toEqual({ valid: true })
    })

    it('accepts valid single response object with scalar fields', () => {
      const json = JSON.stringify({
        staff_id: 230247,
        staff_name: '示例员工',
        staff_code: 'DEMO001',
        email: 'demo@example.com',
        phone: '00000000000',
        address: 'nil',
        created_date: '2025-05-12 16:24:52.0',
        state: 'X',
        is_active: true,
        remark: null
      })
      const res = validateResponseJson(json)
      expect(res.valid).toBe(true)
    })

    it('accepts valid homogeneous object array', () => {
      const json = JSON.stringify([
        { staff_id: 1, staff_name: '员工A', active: true, note: null },
        { staff_id: 2, staff_name: '员工B', active: false, note: null }
      ])
      const res = validateResponseJson(json)
      expect(res.valid).toBe(true)
    })

    it('rejects empty response array', () => {
      const res = validateResponseJson('[]')
      expect(res.valid).toBe(false)
      expect(res.error).toContain('非空的同结构对象数组')
    })

    it('rejects array containing non-objects', () => {
      const res = validateResponseJson('[1, 2, 3]')
      expect(res.valid).toBe(false)
      expect(res.error).toContain('响应示例数组只能包含同结构对象')
    })

    it('rejects heterogeneous object array with mismatched keys', () => {
      const json = JSON.stringify([
        { id: 1, name: 'Alice' },
        { id: 2, role: 'Admin' }
      ])
      const res = validateResponseJson(json)
      expect(res.valid).toBe(false)
      expect(res.error).toContain('必须有相同字段和标量类型')
    })

    it('rejects heterogeneous scalar types for the same field in array', () => {
      // number vs string
      const json1 = JSON.stringify([
        { id: 1, name: 'Alice' },
        { id: '2', name: 'Bob' }
      ])
      const res1 = validateResponseJson(json1)
      expect(res1.valid).toBe(false)
      expect(res1.error).toContain('必须有相同字段和标量类型')

      // number vs null
      const json2 = JSON.stringify([
        { id: 1, note: null },
        { id: 2, note: 123 }
      ])
      const res2 = validateResponseJson(json2)
      expect(res2.valid).toBe(false)
      expect(res2.error).toContain('必须有相同字段和标量类型')
    })

    it('rejects response field with dot in name', () => {
      const res = validateResponseJson('{"staff.id": 1}')
      expect(res.valid).toBe(false)
      expect(res.error).toContain('包含不支持的字段名')
    })

    it('rejects response field with control characters or DEL', () => {
      expect(validateResponseJson('{"staff\\u0000id": 1}').valid).toBe(false)
      expect(validateResponseJson('{"staff\\u001fid": 1}').valid).toBe(false)
      expect(validateResponseJson('{"staff\\u007fid": 1}').valid).toBe(false)
    })

    it('rejects response field longer than 128 characters', () => {
      const longKey = 'k'.repeat(129)
      const res = validateResponseJson(`{"${longKey}": 1}`)
      expect(res.valid).toBe(false)
      expect(res.error).toContain('包含不支持的字段名')
    })

    it('rejects nested object in response', () => {
      const json = '{"id": 1, "profile": {"age": 30}}'
      const res = validateResponseJson(json)
      expect(res.valid).toBe(false)
      expect(res.error).toContain('当前仅支持平面标量响应，不支持响应外壳')
    })

    it('rejects nested array in response', () => {
      const json = '{"id": 1, "tags": ["admin", "dev"]}'
      const res = validateResponseJson(json)
      expect(res.valid).toBe(false)
      expect(res.error).toContain('当前仅支持平面标量响应，不支持响应外壳')
    })

    it('rejects primitives at root', () => {
      expect(validateResponseJson('"string"').valid).toBe(false)
      expect(validateResponseJson('123').valid).toBe(false)
      expect(validateResponseJson('true').valid).toBe(false)
      expect(validateResponseJson('null').valid).toBe(false)
    })

    it('rejects size > 16 KiB on raw string including whitespace', () => {
      const oversized = '{"id":1}' + ' '.repeat(16377)
      const res = validateResponseJson(oversized)
      expect(res.valid).toBe(false)
      expect(res.error).toContain('16 KiB 限制')
    })
  })
})
