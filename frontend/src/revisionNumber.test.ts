import { describe, expect, it } from 'vitest'
import {
  validRevisionNumber,
  revisionVersion,
} from './revisionNumber'
import {
  applyPublishReceiptToState,
  captureInvocation,
  invocationIsCurrent,
} from './publishedState'
import type { Endpoint, PublishResult } from './types'
import type { PublishedContract } from './publishedContract'

describe('revisionNumber', () => {
  describe('validRevisionNumber', () => {
    it('accepts positive safe integers', () => {
      expect(validRevisionNumber(1)).toBe(1)
      expect(validRevisionNumber(2)).toBe(2)
      expect(validRevisionNumber(100)).toBe(100)
      expect(validRevisionNumber(Number.MAX_SAFE_INTEGER)).toBe(Number.MAX_SAFE_INTEGER)
    })

    it('rejects zero and negative numbers', () => {
      expect(validRevisionNumber(0)).toBeNull()
      expect(validRevisionNumber(-1)).toBeNull()
      expect(validRevisionNumber(-999)).toBeNull()
    })

    it('rejects non-integers and non-finite numbers', () => {
      expect(validRevisionNumber(1.5)).toBeNull()
      expect(validRevisionNumber(0.1)).toBeNull()
      expect(validRevisionNumber(NaN)).toBeNull()
      expect(validRevisionNumber(Infinity)).toBeNull()
      expect(validRevisionNumber(-Infinity)).toBeNull()
    })

    it('rejects string numbers without type coercion', () => {
      expect(validRevisionNumber('1')).toBeNull()
      expect(validRevisionNumber('2')).toBeNull()
      expect(validRevisionNumber('v1')).toBeNull()
      expect(validRevisionNumber('')).toBeNull()
    })

    it('rejects null, undefined, booleans, and objects', () => {
      expect(validRevisionNumber(null)).toBeNull()
      expect(validRevisionNumber(undefined)).toBeNull()
      expect(validRevisionNumber(true)).toBeNull()
      expect(validRevisionNumber(false)).toBeNull()
      expect(validRevisionNumber({})).toBeNull()
      expect(validRevisionNumber([1])).toBeNull()
    })
  })

  describe('revisionVersion', () => {
    it('formats valid positive numbers as v${n}', () => {
      expect(revisionVersion(1)).toBe('v1')
      expect(revisionVersion(2, 'uuid-2')).toBe('v2')
      expect(revisionVersion(10, null)).toBe('v10')
    })

    it('shows "版本号待同步" when revisionNumber is missing or invalid but revisionId exists', () => {
      expect(revisionVersion(null, '8a7b6c5d-4e3f-2a1b')).toBe('版本号待同步')
      expect(revisionVersion(undefined, '8a7b6c5d-4e3f-2a1b')).toBe('版本号待同步')
      expect(revisionVersion(0, '8a7b6c5d-4e3f-2a1b')).toBe('版本号待同步')
      expect(revisionVersion(-1, '8a7b6c5d-4e3f-2a1b')).toBe('版本号待同步')
      expect(revisionVersion('2', '8a7b6c5d-4e3f-2a1b')).toBe('版本号待同步')
      expect(revisionVersion(NaN, '8a7b6c5d-4e3f-2a1b')).toBe('版本号待同步')
    })

    it('shows empty fallback when both revisionNumber and revisionId are absent', () => {
      expect(revisionVersion(null, null)).toBe('—')
      expect(revisionVersion(undefined, undefined)).toBe('—')
      expect(revisionVersion(null, '')).toBe('—')
      expect(revisionVersion(null, '   ')).toBe('—')
      expect(revisionVersion(null, null, '尚未保存')).toBe('尚未保存')
      expect(revisionVersion(null, null, '尚未测试')).toBe('尚未测试')
      expect(revisionVersion(null, null, '未发布')).toBe('未发布')
    })

    it('does not guess v1 or use rowVersion as revisionNumber', () => {
      const legacyRowVersion = 1
      expect(revisionVersion(null, 'legacy-uuid')).not.toBe(`v${legacyRowVersion}`)
      expect(revisionVersion(null, 'legacy-uuid')).toBe('版本号待同步')
    })
  })

  describe('Three distinct states sample (Draft v3, Tested v2, Online v1)', () => {
    function makeThreeStateEndpoint(): Endpoint {
      return {
        id: 'ep-three-states',
        appId: 'app-1',
        name: '多版本测试接口',
        path: '/three-states',
        method: 'POST',
        contentType: 'application/json',
        datasourceId: 'ds-1',
        jsonExample: '{}',
        params: [],
        sql: 'SELECT 3',
        timeoutSec: 5,
        maxReturnRows: 100,
        maxAffectedRows: 0,
        outputFields: [],
        testStatus: 'passed',
        testedStamp: 'uuid-v2',
        // Draft is v3
        revisionId: 'uuid-v3',
        revisionNumber: 3,
        // Tested is v2
        testedRevisionId: 'uuid-v2',
        testedRevisionNumber: 2,
        testedAt: '2026-10-14T01:00:00Z',
        // Online is v1
        published: true,
        publishedRevisionId: 'uuid-v1',
        publishedRevisionNumber: 1,
        publishedAt: '2026-10-14T00:00:00Z',
        publishedContract: {
          revisionId: 'uuid-v1',
          revisionNumber: 1,
          method: 'POST',
          path: '/three-states',
          contentType: 'application/json',
          jsonExample: '{}',
          params: [],
        },
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/three-states',
        lastTest: {
          unreachable: false,
          committed: false,
          outcome: 'passed',
          rolledBack: true,
          limitExceeded: null,
          statements: [],
          outputFields: [],
          revisionId: 'uuid-v2',
          revisionNumber: 2,
          testedAt: '2026-10-14T01:00:00Z',
        },
        createdAt: '2026-10-14T00:00:00Z',
        updatedAt: '2026-10-14T02:00:00Z',
      }
    }

    it('correctly distinguishes draft v3, tested v2, and published v1', () => {
      const ep = makeThreeStateEndpoint()

      const draftLabel = revisionVersion(ep.revisionNumber, ep.revisionId, '尚未保存')
      const testedLabel = revisionVersion(ep.testedRevisionNumber, ep.testedRevisionId, '尚未测试')
      const onlineLabel = revisionVersion(
        ep.publishedContract?.revisionNumber ?? ep.publishedRevisionNumber,
        ep.publishedContract?.revisionId ?? ep.publishedRevisionId,
        '未发布',
      )

      expect(draftLabel).toBe('v3')
      expect(testedLabel).toBe('v2')
      expect(onlineLabel).toBe('v1')
    })
  })

  describe('Publish receipt and legacy response compatibility', () => {
    it('applies publishedRevisionNumber from publish receipt', () => {
      const ep: Endpoint = {
        id: 'ep-pub',
        appId: 'app-1',
        name: '发布测试',
        path: '/pub',
        method: 'POST',
        contentType: 'application/json',
        datasourceId: 'ds-1',
        jsonExample: '{}',
        params: [],
        sql: 'SELECT 1',
        timeoutSec: 5,
        maxReturnRows: 100,
        maxAffectedRows: 0,
        outputFields: [],
        testStatus: 'passed',
        testedStamp: 'uuid-v2',
        revisionId: 'uuid-v2',
        revisionNumber: 2,
        testedRevisionId: 'uuid-v2',
        testedRevisionNumber: 2,
        published: false,
        publishedRevisionId: null,
        publishedRevisionNumber: null,
        publishedAt: null,
        publishedContract: null,
        callUrl: null,
        lastTest: null,
        createdAt: '2026-10-14T00:00:00Z',
        updatedAt: '2026-10-14T00:00:00Z',
      }

      const receipt: PublishResult = {
        ok: true,
        blocked: false,
        message: '发布成功',
        revisionId: 'uuid-v2',
        revisionNumber: 2,
        publishedRevisionId: 'uuid-v2',
        publishedRevisionNumber: 2,
        publishedAt: '2026-10-14T02:30:00Z',
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/pub',
        publishedContract: {
          revisionId: 'uuid-v2',
          revisionNumber: 2,
          method: 'POST',
          path: '/pub',
          contentType: 'application/json',
          jsonExample: '{}',
          params: [],
        },
        blockReasons: [],
      }

      const updated = applyPublishReceiptToState(ep, receipt)
      expect(updated.published).toBe(true)
      expect(updated.publishedRevisionNumber).toBe(2)
      expect(updated.publishedContract?.revisionNumber).toBe(2)
      expect(revisionVersion(updated.publishedRevisionNumber, updated.publishedRevisionId)).toBe('v2')
    })

    it('handles legacy publish receipt without revisionNumber gracefully', () => {
      const ep: Endpoint = {
        id: 'ep-pub-legacy',
        appId: 'app-1',
        name: '旧发布测试',
        path: '/pub-legacy',
        method: 'POST',
        contentType: 'application/json',
        datasourceId: 'ds-1',
        jsonExample: '{}',
        params: [],
        sql: 'SELECT 1',
        timeoutSec: 5,
        maxReturnRows: 100,
        maxAffectedRows: 0,
        outputFields: [],
        testStatus: 'passed',
        testedStamp: 'uuid-legacy',
        revisionId: 'uuid-legacy',
        testedRevisionId: 'uuid-legacy',
        published: false,
        publishedRevisionId: null,
        publishedRevisionNumber: null,
        publishedAt: null,
        publishedContract: null,
        callUrl: null,
        lastTest: null,
        createdAt: '2026-10-14T00:00:00Z',
        updatedAt: '2026-10-14T00:00:00Z',
      }

      const legacyReceipt: PublishResult = {
        ok: true,
        blocked: false,
        message: '发布成功',
        revisionId: 'uuid-legacy',
        publishedRevisionId: 'uuid-legacy',
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/pub-legacy',
        publishedContract: {
          revisionId: 'uuid-legacy',
          method: 'POST',
          path: '/pub-legacy',
          contentType: 'application/json',
          jsonExample: '{}',
          params: [],
        },
        blockReasons: [],
      }

      const updated = applyPublishReceiptToState(ep, legacyReceipt)
      expect(updated.published).toBe(true)
      expect(updated.publishedRevisionId).toBe('uuid-legacy')
      // Missing revisionNumber in legacy receipt should result in null/undefined, not guessed
      expect(updated.publishedRevisionNumber).toBeNull()
      expect(revisionVersion(updated.publishedRevisionNumber, updated.publishedRevisionId)).toBe('版本号待同步')
    })
  })

  describe('Asynchronous invocation captures target revisionNumber', () => {
    it('captures revisionNumber at invocation time and does not overwrite with subsequent online changes', () => {
      const initialContract: PublishedContract = {
        revisionId: 'uuid-v1',
        revisionNumber: 1,
        method: 'POST',
        path: '/test-async',
        contentType: 'application/json',
        jsonExample: '{"val": 1}',
        params: [],
      }

      // Capture at invocation time
      const snapshot = captureInvocation(1, initialContract, '/test-async', { val: 1 })
      expect(snapshot.revisionId).toBe('uuid-v1')
      expect(snapshot.revisionNumber).toBe(1)
      expect(revisionVersion(snapshot.revisionNumber, snapshot.revisionId)).toBe('v1')

      // Later, online contract changes to v2
      const updatedContract: PublishedContract = {
        revisionId: 'uuid-v2',
        revisionNumber: 2,
        method: 'POST',
        path: '/test-async',
        contentType: 'application/json',
        jsonExample: '{"val": 2}',
        params: [],
      }

      // Captured snapshot still retains original v1
      expect(snapshot.revisionNumber).toBe(1)
      expect(snapshot.revisionId).toBe('uuid-v1')
      expect(revisionVersion(snapshot.revisionNumber, snapshot.revisionId)).toBe('v1')
      expect(revisionVersion(updatedContract.revisionNumber, updatedContract.revisionId)).toBe('v2')

      // Invocation status check correctly identifies that online version changed
      expect(invocationIsCurrent(snapshot, 1, updatedContract)).toBe(false)
      expect(invocationIsCurrent(snapshot, 1, initialContract)).toBe(true)
    })
  })
})
