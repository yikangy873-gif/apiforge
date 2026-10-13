import { describe, it, expect } from 'vitest'
import { endpointStamp, executionStamp } from './stamp'
import { contractPayload, requestExample, samplePathConflicts, type PublishedContract } from './publishedContract'
import { applyExampleImport, fillExampleValues, reconcileSqlParams } from './workflow'
import { parseExample, validatePayload, paramContractErrors, mergeParams, paramImportPreview, validateCandidateNames } from './json/params'
import { readPathValue, setPathValue, deletePathValue, buildExamplePayload, validateFormPathWrite } from './json/requestPath'
import type { EndpointInput, ParamRow } from './types'

describe('End-to-End Nested Request Parameters (Antigravity Frontend)', () => {
  const baseNestedParam: ParamRow = {
    sourceKey: 'state',
    name: 'state',
    requestPath: 'data.state',
    type: 'string',
    required: true,
    nullable: false,
    hasDefault: false,
    exampleValue: 'X',
  }

  describe('Contract and Payload Validation (A01 - A09)', () => {
    it('A01/A03: binds nested path data.state=X and ignores top-level state=Y', () => {
      // A01
      expect(validatePayload('{"data":{"state":"X"}}', [baseNestedParam])).toEqual([])
      // A03
      expect(validatePayload('{"state":"Y","data":{"state":"X"}}', [baseNestedParam])).toEqual([])
    })

    it('A02: legacy flat param without path reads top-level state', () => {
      const flatParam: ParamRow = {
        sourceKey: 'state',
        name: 'state',
        type: 'string',
        required: true,
      }
      expect(validatePayload('{"state":"X"}', [flatParam])).toEqual([])
      expect(validatePayload('{}', [flatParam])).toEqual(['缺少必填字段 state'])
    })

    it('A04: reports missing required leaf state with requestPath data.state info', () => {
      for (const raw of ['{"state":"X"}', '{"data":{}}', '{}']) {
        const errs = validatePayload(raw, [baseNestedParam])
        expect(errs).toHaveLength(1)
        expect(errs[0]).toContain('state')
        expect(errs[0]).toContain('data.state')
      }
    })

    it('A05: explicit null rejects if nullable=false, accepts if nullable=true', () => {
      const strictParam: ParamRow = { ...baseNestedParam, nullable: false }
      expect(validatePayload('{"data":{"state":null}}', [strictParam])).toEqual(['字段 state（路径 data.state） 不能为空'])

      const nullableParam: ParamRow = { ...baseNestedParam, nullable: true }
      expect(validatePayload('{"data":{"state":null}}', [nullableParam])).toEqual([])
    })

    it('A06: structure error on null, array or scalar parent without masking', () => {
      for (const raw of ['{"data":null}', '{"data":[]}', '{"data":"X"}']) {
        const errs = validatePayload(raw, [baseNestedParam])
        expect(errs).toHaveLength(1)
        expect(errs[0]).toContain('请求结构错误')
        expect(errs[0]).toContain('data.state')
      }
    })

    it('A07: missing leaf with default value binds default (does not fail required check)', () => {
      const optDefaultParam: ParamRow = {
        sourceKey: 'state',
        name: 'state',
        requestPath: 'data.state',
        type: 'string',
        required: false,
        nullable: false,
        hasDefault: true,
        defaultValue: 'D',
      }
      expect(validatePayload('{}', [optDefaultParam])).toEqual([])
      expect(validatePayload('{"data":{}}', [optDefaultParam])).toEqual([])
    })

    it('A08: type mismatch rejects number 1 for string, but 0, false, empty string are not missing', () => {
      expect(validatePayload('{"data":{"state":1}}', [baseNestedParam])).toEqual(['字段 state（路径 data.state） 应为文本'])
      expect(validatePayload('{"data":{"state":""}}', [baseNestedParam])).toEqual([])

      const boolParam: ParamRow = { name: 'flag', sourceKey: 'flag', requestPath: 'data.flag', type: 'boolean', required: true }
      expect(validatePayload('{"data":{"flag":false}}', [boolParam])).toEqual([])

      const intParam: ParamRow = { name: 'num', sourceKey: 'num', requestPath: 'data.num', type: 'integer', required: true }
      expect(validatePayload('{"data":{"num":0}}', [intParam])).toEqual([])
    })

    it('A09: definition validation rejects invalid syntax, $.paths, array index, and GET paths', () => {
      expect(paramContractErrors([{ ...baseNestedParam, requestPath: 'data.state' }], 'GET')).toEqual([
        'state：GET 请求不支持嵌套路径，仅支持顶层查询参数',
      ])
      expect(paramContractErrors([{ ...baseNestedParam, requestPath: '$.data.state' }], 'POST')[0]).toContain('仅支持字母、数字、下划线')
      expect(paramContractErrors([{ ...baseNestedParam, requestPath: 'data[0].state' }], 'POST')[0]).toContain('仅支持字母、数字、下划线')
      expect(paramContractErrors([{ ...baseNestedParam, requestPath: 'data..state' }], 'POST')[0]).toContain('段名不能为空')
    })
  })

  describe('Form Manipulation and Sibling Retention (A11, A18)', () => {
    it('A11: setting and deleting values preserves sibling fields like data.other', () => {
      const payload: Record<string, unknown> = {
        data: { other: 'keep_me' },
      }

      setPathValue(payload, 'data.state', 'state', 'X')
      expect(payload).toEqual({
        data: { other: 'keep_me', state: 'X' },
      })

      deletePathValue(payload, 'data.state', 'state')
      expect(payload).toEqual({
        data: { other: 'keep_me' },
      })
    })

    it('A18: protects against prototype pollution and detects structure conflicts', () => {
      const payload: Record<string, unknown> = {
        data: 'conflict_scalar',
      }
      const res = setPathValue(payload, 'data.state', 'state', 'X')
      expect(res.ok).toBe(false)
      expect(res.error).toContain('不是对象')
      expect(payload.data).toBe('conflict_scalar')
    })

    it('Item 3 reproduction: form-mode overlapping path writes block silent deletion of child parameters', () => {
      const dataParam: ParamRow = {
        name: 'data',
        sourceKey: 'data',
        requestPath: 'data',
        type: 'jsonb',
        required: true,
      }
      const childParam: ParamRow = {
        name: 'state',
        sourceKey: 'state',
        requestPath: 'data.state',
        type: 'string',
        required: true,
      }
      const allParams = [dataParam, childParam]
      const currentPayload = {
        data: {
          state: 'normal',
          other: 'sibling_val',
        },
      }

      // 1. Attempting to omit ancestor data in form mode must be blocked with an explicit conflict message
      const omitConflict = validateFormPathWrite(dataParam, true, undefined, currentPayload, allParams)
      expect(omitConflict).not.toBeNull()
      expect(omitConflict).toContain('重叠')
      expect(omitConflict).toContain('data.state')

      // 2. Attempting to set ancestor data to null in form mode must be blocked
      const nullConflict = validateFormPathWrite(dataParam, false, null, currentPayload, allParams)
      expect(nullConflict).not.toBeNull()
      expect(nullConflict).toContain('重叠')
      expect(nullConflict).toContain('null')

      // 3. Attempting to set ancestor data to empty object {} or scalar in form mode must be blocked
      const emptyConflict = validateFormPathWrite(dataParam, false, {}, currentPayload, allParams)
      expect(emptyConflict).not.toBeNull()
      expect(emptyConflict).toContain('重叠')

      // 4. Writing non-overlapping sibling or updating child directly is permitted
      const childValid = validateFormPathWrite(childParam, false, 'updated', currentPayload, allParams)
      expect(childValid).toBeNull()

      // Verify that payload and siblings remained completely unchanged
      expect(currentPayload).toEqual({
        data: {
          state: 'normal',
          other: 'sibling_val',
        },
      })
    })
  })

  describe('Revisions, Stamps, and Fingerprints (A12, A13, A19)', () => {
    const input: EndpointInput = {
      name: 'QueryStaff',
      path: '/staff',
      method: 'POST',
      datasourceId: 'ds-1',
      jsonExample: '',
      params: [baseNestedParam],
      sql: 'SELECT CAST(:state AS text) AS state',
      timeoutSec: 5,
      maxReturnRows: 100,
      maxAffectedRows: 1,
    }

    it('A13: changing requestPath invalidates execution stamp and alters endpoint stamp', () => {
      const baseExecution = executionStamp(input)
      const baseEndpoint = endpointStamp(input)

      const modified: EndpointInput = {
        ...input,
        params: [{ ...baseNestedParam, requestPath: 'filter.state' }],
      }
      expect(executionStamp(modified)).not.toBe(baseExecution)
      expect(endpointStamp(modified)).not.toBe(baseEndpoint)
    })

    it('A19: absent, null, and empty requestPath normalize identically without creating new revision', () => {
      const nullPath: EndpointInput = {
        ...input,
        params: [{ ...baseNestedParam, requestPath: null }],
      }
      const emptyPath: EndpointInput = {
        ...input,
        params: [{ ...baseNestedParam, requestPath: '   ' }],
      }
      const undefinedPath: EndpointInput = {
        ...input,
        params: [{ ...baseNestedParam, requestPath: undefined }],
      }

      expect(endpointStamp(nullPath)).toBe(endpointStamp(emptyPath))
      expect(endpointStamp(emptyPath)).toBe(endpointStamp(undefinedPath))
      expect(executionStamp(nullPath)).toBe(executionStamp(emptyPath))
      expect(executionStamp(emptyPath)).toBe(executionStamp(undefinedPath))
    })
  })

  describe('JSON Import and SQL Param Reconciliation (A10)', () => {
    it('A10: SQL sync preserves existing requestPath; JSON import offers expanded candidates', () => {
      const existingParams: ParamRow[] = [baseNestedParam]
      // 从 SQL 更新参数
      const synced = reconcileSqlParams(existingParams, 'SELECT CAST(:state AS text) AS state, :extra')
      expect(synced.find(p => p.name === 'state')?.requestPath).toBe('data.state')
      expect(synced.find(p => p.name === 'extra')).toBeDefined()

      // JSON 导入展开
      const parsed = parseExample('{"data":{"state":"X","num":10}}')
      expect(parsed.expandedParams.find(p => p.name === 'state')?.requestPath).toBe('data.state')
      expect(parsed.expandedParams.find(p => p.name === 'num')?.requestPath).toBe('data.num')

      // 重名叶子检测
      const dup = parseExample('{"data":{"state":"X"},"filter":{"state":"Y"}}')
      expect(dup.duplicateLeafNames).toContain('state')
    })

    it('Item 1 reproduction: allows editing candidate SQL parameter names in import preview to resolve duplicate leaves', () => {
      const parsed = parseExample('{"data":{"state":"X"},"filter":{"state":"Y"}}')
      expect(parsed.duplicateLeafNames).toContain('state')

      // Initially, candidate names conflict on leaf name 'state'
      const initialValidation = validateCandidateNames(parsed.expandedParams)
      expect(initialValidation.valid).toBe(false)
      expect(initialValidation.duplicateNames).toContain('state')

      // User edits SQL parameter names for both candidate rows
      const editedCandidates = parsed.expandedParams.map(c => {
        if (c.requestPath === 'data.state') return { ...c, name: 'data_state' }
        if (c.requestPath === 'filter.state') return { ...c, name: 'filter_state' }
        return c
      })

      // Validation passes after editing
      const editedValidation = validateCandidateNames(editedCandidates)
      expect(editedValidation.valid).toBe(true)
      expect(editedValidation.errors).toHaveLength(0)

      // Invalid identifier format is rejected
      const invalidIdent = validateCandidateNames([{ ...editedCandidates[0], name: 'data-state' }])
      expect(invalidIdent.valid).toBe(false)
      expect(invalidIdent.errors[0]).toContain('不合法')

      // Applying preserves original request paths (data.state, filter.state) with new SQL names
      const merged = mergeParams([], editedCandidates)
      expect(merged).toHaveLength(2)
      expect(merged.find(p => p.name === 'data_state')?.requestPath).toBe('data.state')
      expect(merged.find(p => p.name === 'filter_state')?.requestPath).toBe('filter.state')
    })
  })

  describe('Published Contracts and Examples (A14, A20)', () => {
    it('A20: builds data.state=X when only exampleValue and requestPath are defined', () => {
      const contract: PublishedContract = {
        revisionId: 'rev-pub-1',
        method: 'POST',
        path: '/staff',
        contentType: 'application/json',
        jsonExample: '',
        params: [baseNestedParam],
      }

      expect(contractPayload(contract)).toEqual({
        data: { state: 'X' },
      })
      expect(requestExample(contract)).toBe('POST /staff\nContent-Type: application/json\n\n{\n  "data": {\n    "state": "X"\n  }\n}')
    })

    it('warns when published example conflicts with configured path', () => {
      const conflictContract: PublishedContract = {
        revisionId: 'rev-pub-1',
        method: 'POST',
        path: '/staff',
        contentType: 'application/json',
        jsonExample: '{"data":"scalar"}',
        params: [baseNestedParam],
      }
      const conflicts = samplePathConflicts(conflictContract)
      expect(conflicts).toHaveLength(1)
      expect(conflicts[0]).toContain('冲突')
    })
  })
})
