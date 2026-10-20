import { describe, it, expect, vi, beforeEach } from 'vitest'
import { buildOpenFetch, asScriptTest, testRevision } from './api/client'
import { createStore } from './api/localStore'
import { requestExample, requestCurl, type PublishedContract } from './publishedContract'
import { classifyPublishReceipt } from './publishedState'
import { paramContractErrors, validatePayload } from './json/params'
import { analyzeScript } from './sql/analyze'
import { transactionStatusLabel } from './testResult'
import {
  DEFAULT_GROOVY_RESPONSE_SCRIPT,
  GROOVY_EXAMPLES,
  scriptRequiresExternalCalls,
} from './scriptResponse'
import { testRequest } from './workflow'
import type { EndpointInput, Endpoint, ScriptTestRequest, HttpMethod } from './types'

describe('Extended Http Methods (PUT/DELETE) and Groovy HTTP Behavior Tests', () => {
  describe('1. HttpMethod: PUT & DELETE payload binding, examples, curls and store persistence', () => {
    it('buildOpenFetch uses uppercase PUT and DELETE with application/json body', () => {
      const putFetch = buildOpenFetch('/api/open/demo/orders/123', 'PUT', { status: 'paid' })
      expect(putFetch.init.method).toBe('PUT')
      expect(putFetch.init.headers).toEqual({ 'Content-Type': 'application/json' })
      expect(putFetch.init.body).toBe(JSON.stringify({ status: 'paid' }))

      const deleteFetch = buildOpenFetch('/api/open/demo/orders/123', 'DELETE', { reason: 'cancelled' })
      expect(deleteFetch.init.method).toBe('DELETE')
      expect(deleteFetch.init.headers).toEqual({ 'Content-Type': 'application/json' })
      expect(deleteFetch.init.body).toBe(JSON.stringify({ reason: 'cancelled' }))
    })

    it('requestExample and requestCurl preserve PUT and DELETE without converting to POST', () => {
      const putContract: PublishedContract = {
        revisionId: 'rev-put-1',
        method: 'PUT',
        path: '/orders/:id',
        contentType: 'application/json',
        jsonExample: JSON.stringify({ orderId: 'O-100', status: 'shipped' }),
        params: [
          { sourceKey: 'orderId', name: 'orderId', type: 'string', required: true },
          { sourceKey: 'status', name: 'status', type: 'string', required: true },
        ],
      }

      const putExample = requestExample(putContract)
      expect(putExample).toMatch(/^PUT \/orders\/:id/)
      expect(putExample).toContain('"orderId": "O-100"')
      expect(putExample).toContain('Content-Type: application/json')

      const putCurl = requestCurl(putContract, 'http://127.0.0.1:18080')
      expect(putCurl).toContain("curl -X PUT 'http://127.0.0.1:18080/orders/:id'")
      expect(putCurl).toContain('--data-raw')

      const deleteContract: PublishedContract = {
        revisionId: 'rev-del-1',
        method: 'DELETE',
        path: '/orders/:id',
        contentType: 'application/json',
        jsonExample: JSON.stringify({ orderId: 'O-100' }),
        params: [
          { sourceKey: 'orderId', name: 'orderId', type: 'string', required: true },
        ],
      }

      const delExample = requestExample(deleteContract)
      expect(delExample).toMatch(/^DELETE \/orders\/:id/)
      expect(delExample).toContain('"orderId": "O-100"')

      const delCurl = requestCurl(deleteContract, 'http://127.0.0.1:18080')
      expect(delCurl).toContain("curl -X DELETE 'http://127.0.0.1:18080/orders/:id'")
    })

    it('classifyPublishReceipt accepts published contracts with PUT and DELETE methods', () => {
      const putReceipt = classifyPublishReceipt({
        ok: true,
        blocked: false,
        publishedRevisionId: 'rev-put-1',
        callUrl: 'PUT http://127.0.0.1:18080/api/open/demo/orders',
        publishedContract: {
          revisionId: 'rev-put-1',
          method: 'PUT' as HttpMethod,
          path: '/orders',
          contentType: 'application/json',
          jsonExample: '{}',
          params: [],
        },
      })
      expect(putReceipt.type).toBe('success')

      const delReceipt = classifyPublishReceipt({
        ok: true,
        blocked: false,
        publishedRevisionId: 'rev-del-1',
        callUrl: 'DELETE http://127.0.0.1:18080/api/open/demo/orders',
        publishedContract: {
          revisionId: 'rev-del-1',
          method: 'DELETE' as HttpMethod,
          path: '/orders',
          contentType: 'application/json',
          jsonExample: '{}',
          params: [],
        },
      })
      expect(delReceipt.type).toBe('success')
    })

    it('localStore preserves PUT and DELETE methods without falling back to POST', () => {
      const storageMap = new Map<string, string>()
      const storage = {
        getItem: (k: string) => storageMap.get(k) ?? null,
        setItem: (k: string, v: string) => storageMap.set(k, v),
        removeItem: (k: string) => storageMap.delete(k),
      }
      const store = createStore(storage)

      const app = store.createApp({ name: 'App1', code: 'app1' })
      const ds = store.createDatasource({
        name: 'PG',
        dbType: 'postgresql',
        host: 'localhost',
        port: 5432,
        database: 'db',
        schema: 'public',
        username: 'u',
        options: '',
      })

      const epPut = store.createEndpoint(app.id, {
        name: 'Update Order',
        path: '/orders',
        method: 'PUT',
        datasourceId: ds.id,
        jsonExample: '{}',
        params: [],
        sql: 'UPDATE orders SET status = :status WHERE id = :id',
        timeoutSec: 5,
        maxReturnRows: 10,
        maxAffectedRows: 1,
      })
      expect(epPut.method).toBe('PUT')

      const loadedPut = store.getEndpoint(app.id, epPut.id)
      expect(loadedPut?.method).toBe('PUT')

      const epDel = store.createEndpoint(app.id, {
        name: 'Delete Order',
        path: '/orders',
        method: 'DELETE',
        datasourceId: ds.id,
        jsonExample: '{}',
        params: [],
        sql: 'DELETE FROM orders WHERE id = :id',
        timeoutSec: 5,
        maxReturnRows: 10,
        maxAffectedRows: 1,
      })
      expect(epDel.method).toBe('DELETE')

      const loadedDel = store.getEndpoint(app.id, epDel.id)
      expect(loadedDel?.method).toBe('DELETE')
    })

    it('paramContractErrors and validatePayload allow nested paths, arrays and JSON bodies for PUT and DELETE', () => {
      const nestedParam = {
        sourceKey: 'data.status',
        name: 'status',
        requestPath: 'data.status',
        type: 'string' as const,
        required: true,
      }

      // GET rejects nested paths, but PUT and DELETE allow them
      expect(paramContractErrors([nestedParam], 'GET').length).toBeGreaterThan(0)
      expect(paramContractErrors([nestedParam], 'PUT')).toEqual([])
      expect(paramContractErrors([nestedParam], 'DELETE')).toEqual([])

      const arrayParam = {
        sourceKey: 'tags',
        name: 'tags',
        type: 'array' as const,
        itemType: 'string' as const,
        required: true,
      }
      // GET rejects array/json params, PUT and DELETE allow them
      expect(paramContractErrors([arrayParam], 'GET').length).toBeGreaterThan(0)
      expect(paramContractErrors([arrayParam], 'PUT')).toEqual([])
      expect(paramContractErrors([arrayParam], 'DELETE')).toEqual([])

      // Payload validation
      expect(validatePayload('{"data":{"status":"active"}}', [nestedParam], 'PUT')).toEqual([])
      expect(validatePayload('{"data":{"status":"active"}}', [nestedParam], 'DELETE')).toEqual([])
    })

    it('analyzeScript allows write operations in PUT and DELETE scripts', () => {
      const updateSql = 'UPDATE orders SET status = :status WHERE id = :id'
      const putAnalysis = analyzeScript(updateSql, { method: 'PUT', maxAffectedRows: 1 })
      expect(putAnalysis.errors).toEqual([])
      expect(putAnalysis.statements[0].readWrite).toBe('写')

      const deleteSql = 'DELETE FROM orders WHERE id = :id'
      const delAnalysis = analyzeScript(deleteSql, { method: 'DELETE', maxAffectedRows: 1 })
      expect(delAnalysis.errors).toEqual([])
      expect(delAnalysis.statements[0].readWrite).toBe('写')

      // GET still rejects write operations
      const getAnalysis = analyzeScript(updateSql, { method: 'GET', maxAffectedRows: 1 })
      expect(getAnalysis.errors.some(e => e.includes('只能只读'))).toBe(true)
    })
  })

  describe('2. Pure Groovy Script (SQL empty & responseScript non-empty)', () => {
    it('identifies pure Groovy scripts without datasource and without SQL', () => {
      const pureInput: EndpointInput = {
        name: 'Pure Groovy Call',
        path: '/external/orders',
        method: 'POST',
        datasourceId: null,
        sql: '',
        responseScript: 'def payload = [orderId: request.body.orderId]; def res = http.request([method: "POST", url: "https://partner.example/orders", body: payload]); return [code: 200, data: res.body]',
        jsonExample: '{"orderId":"123"}',
        params: [
          { sourceKey: 'orderId', name: 'orderId', type: 'string', required: true },
        ],
        timeoutSec: 5,
        maxReturnRows: 1000,
        maxAffectedRows: 1,
      }

      const req = testRequest(pureInput, { orderId: '123' })
      expect(req.sql).toBe('')
      expect(req.datasourceId).toBe('')
      expect(req.responseScript).toContain('http.request')
      expect(req.params.length).toBe(1)
    })

    it('scriptRequiresExternalCalls correctly identifies presence of http.request', () => {
      expect(scriptRequiresExternalCalls("def res = http.request([method: 'GET', url: 'https://api.test'])")).toBe(true)
      expect(scriptRequiresExternalCalls("def res = http.request ( [method: 'POST'] )")).toBe(true)
      expect(scriptRequiresExternalCalls('return rows.singleOrNull()')).toBe(false)
      expect(scriptRequiresExternalCalls('return [code: 200, data: rows]')).toBe(false)
      expect(scriptRequiresExternalCalls(null)).toBe(false)
      expect(scriptRequiresExternalCalls('')).toBe(false)
    })

    it('GROOVY_EXAMPLES includes Example A and Example B with controlled http.request', () => {
      const exampleA = GROOVY_EXAMPLES.find(e => e.id === 'http-request-pure' || e.code.includes("method:'POST'") || e.code.includes("method: 'POST'"))
      expect(exampleA).toBeDefined()
      expect(exampleA!.code).toContain('http.request')
      expect(exampleA!.code).toContain('request.body')

      const exampleB = GROOVY_EXAMPLES.find(e => e.id === 'http-request-sql' || e.code.includes("method:'GET'") || e.code.includes("method: 'GET'"))
      expect(exampleB).toBeDefined()
      expect(exampleB!.code).toContain('http.request')
      expect(exampleB!.code).toContain('localData:rows')
    })
  })

  describe('3. External Calls Authorization (allowExternalCalls: boolean)', () => {
    it('testRequest propagates allowExternalCalls when specified', () => {
      const input: EndpointInput = {
        name: 'Test Endpoint',
        path: '/test',
        method: 'POST',
        datasourceId: 'ds-1',
        sql: 'SELECT 1',
        responseScript: 'def res = http.request([method: "GET", url: "https://api.test"]); return res.body',
        jsonExample: '{}',
        params: [],
        timeoutSec: 5,
        maxReturnRows: 10,
        maxAffectedRows: 1,
      }

      const defaultReq = testRequest(input, {})
      expect(defaultReq.allowExternalCalls).toBeUndefined()

      const allowedReq = testRequest(input, {}, true)
      expect(allowedReq.allowExternalCalls).toBe(true)

      const deniedReq = testRequest(input, {}, false)
      expect(deniedReq.allowExternalCalls).toBe(false)
    })

    it('testRevision forwards allowExternalCalls to server request body', async () => {
      const originalFetch = global.fetch
      const fetchMock = vi.fn().mockResolvedValue({
        ok: true,
        status: 200,
        headers: new Headers({ 'Content-Type': 'application/json' }),
        text: async () => JSON.stringify({
          outcome: 'passed',
          committed: false,
          rolledBack: false,
          transactionStatus: 'not_applicable',
          limitExceeded: null,
          statements: [],
          outputFields: [],
          externalCallsPossible: true,
        }),
      })
      global.fetch = fetchMock

      try {
        await testRevision('app-1', 'ep-1', 'rev-1', {
          payload: { id: 1 },
          allowExternalCalls: true,
        })

        expect(fetchMock).toHaveBeenCalled()
        const callInit = fetchMock.mock.calls[0][1] as RequestInit
        const sentBody = JSON.parse(callInit.body as string)
        expect(sentBody.allowExternalCalls).toBe(true)
        expect(sentBody.payload).toEqual({ id: 1 })
      } finally {
        global.fetch = originalFetch
      }
    })
  })

  describe('4. Test Result parsing and transaction status', () => {
    it('asScriptTest parses transactionStatus="not_applicable" and externalCallsPossible', () => {
      const rawResponse = {
        outcome: 'passed',
        committed: false,
        rolledBack: false,
        transactionStatus: 'not_applicable',
        limitExceeded: null,
        statements: [],
        outputFields: [],
        externalCallsPossible: true,
      }

      const parsed = asScriptTest(rawResponse)
      expect(parsed).not.toBeNull()
      expect(parsed!.outcome).toBe('passed')
      expect(parsed!.transactionStatus).toBe('not_applicable')
      expect(parsed!.committed).toBe(false)
      expect(parsed!.rolledBack).toBe(false)
      expect(parsed!.externalCallsPossible).toBe(true)
    })

    it('transactionStatusLabel formats "not_applicable" gracefully without claiming rollback', () => {
      expect(transactionStatusLabel('not_applicable')).toBe('不适用（无 SQL）')
      expect(transactionStatusLabel('rolled_back')).toBe('已回滚')
      expect(transactionStatusLabel('committed')).toBe('已提交')
    })
  })

  describe('5. Legacy SQL regression behavior', () => {
    it('legacy SQL query with return rows.singleOrNull() works unmodified', () => {
      const legacyInput: EndpointInput = {
        name: 'Legacy Staff Query',
        path: '/staff/detail',
        method: 'GET',
        datasourceId: 'ds-1',
        sql: 'SELECT staff_name AS "staffName" FROM staff WHERE id = :id',
        responseScript: DEFAULT_GROOVY_RESPONSE_SCRIPT,
        jsonExample: '{"id":100}',
        params: [
          { sourceKey: 'id', name: 'id', type: 'integer', required: true },
        ],
        timeoutSec: 5,
        maxReturnRows: 1,
        maxAffectedRows: 1,
      }

      const req = testRequest(legacyInput, { id: 100 })
      expect(req.method).toBe('GET')
      expect(req.datasourceId).toBe('ds-1')
      expect(req.sql).toContain('staff_name')
      expect(req.responseScript).toBe('return rows.singleOrNull()')
      expect(scriptRequiresExternalCalls(req.responseScript)).toBe(false)
    })
  })
})
