import { describe, it, expect } from 'vitest'
import { testRequest } from './workflow'
import { endpointStamp } from './stamp'
import type { EndpointInput } from './types'
import { extractGroovyScriptFromEnvelope } from './api/sqlAgent'

describe('Groovy Script Response: Serialization & Stamp Semantics', () => {
  function makeBaseInput(overrides: Partial<EndpointInput> = {}): EndpointInput {
    return {
      name: 'Test Endpoint',
      path: '/api/test',
      method: 'GET',
      pathMode: 'prefixed',
      successHttpStatus: 200,
      datasourceId: 'ds-1',
      sql: 'SELECT id, title, user_id FROM orders',
      params: [{ name: 'id', sourceKey: 'id', type: 'number', required: true, typeConfirmed: true }],
      jsonExample: '{"id": 1}',
      responseShape: 'array',
      responseTemplate: '{"code": "0000", "data": {{data}}}',
      responseEncoding: 'legacy',
      responseScript: '',
      timeoutSec: 30,
      maxReturnRows: 1000,
      maxAffectedRows: 1000,
      ...overrides
    }
  }

  describe('testRequest script mode serialization', () => {
    it('serializes responseScript when mode is script', () => {
      const input = makeBaseInput({
        mode: 'script' as any,
        responseScript: 'def orders = rows.groupBy { it.user_id }; return [data: orders]'
      })
      const req = testRequest(input, {})
      expect(req.responseScript).toBe('def orders = rows.groupBy { it.user_id }; return [data: orders]')
    })

    it('serializes responseScript when mode is undefined (defaults to SQL script)', () => {
      const input = makeBaseInput({
        mode: undefined,
        responseScript: 'return [total: rows.size()]'
      })
      const req = testRequest(input, {})
      expect(req.responseScript).toBe('return [total: rows.size()]')
    })
  })

  describe('endpointStamp semantics with responseScript', () => {
    it('produces identical stamp when responseScript is empty or undefined', () => {
      const input1 = makeBaseInput({ responseScript: '' })
      const input2 = makeBaseInput({ responseScript: undefined })
      const input3 = makeBaseInput({ responseScript: '   ' })
      expect(endpointStamp(input1)).toBe(endpointStamp(input2))
      expect(endpointStamp(input1)).toBe(endpointStamp(input3))
    })

    it('produces different stamp when responseScript is provided', () => {
      const inputEmpty = makeBaseInput({ responseScript: '' })
      const inputScript = makeBaseInput({ responseScript: 'return [data: rows]' })
      expect(endpointStamp(inputEmpty)).not.toBe(endpointStamp(inputScript))
    })
  })

  describe('extractGroovyScriptFromEnvelope production contract', () => {
    it('extracts Groovy script from envelope json', () => {
      const envelope = {
        json: JSON.stringify({
          version: 'groovy-response.v1',
          script: 'return [data: rows]'
        })
      }
      expect(extractGroovyScriptFromEnvelope(envelope)).toBe('return [data: rows]')
    })

    it('returns empty string if envelope is missing, invalid json, or not groovy-response.v1', () => {
      expect(extractGroovyScriptFromEnvelope(undefined)).toBe('')
      expect(extractGroovyScriptFromEnvelope(null)).toBe('')
      expect(extractGroovyScriptFromEnvelope({ json: 'invalid json' })).toBe('')
      expect(extractGroovyScriptFromEnvelope({ json: '{"version":"other","script":"abc"}' })).toBe('')
    })
  })
})
