import { describe, expect, it, vi } from 'vitest'
import {
  applyPublishReceiptToState,
  captureInvocation,
  classifyPublishReceipt,
  confirmInvocation,
  editorPrimaryAction,
  evaluateOnlineSyncStatus,
  invocationIsCurrent,
  PublishCoordinator,
  publishedSnapshot,
  reconcileDraftBaseline,
  savedRevisionIsLive,
} from './publishedState'
import type { Endpoint, EndpointInput, PublishResult } from './types'

describe('publishedState', () => {
  function makeEndpoint(overrides: Partial<Endpoint> = {}): Endpoint {
    return {
      id: 'ep-1',
      appId: 'app-1',
      name: '测试接口',
      path: '/test',
      method: 'POST',
      contentType: 'application/json',
      datasourceId: 'ds-1',
      jsonExample: '{"id": 1}',
      params: [{ name: 'id', type: 'integer', required: true, sourceKey: 'id' }],
      sql: 'SELECT :id AS id',
      timeoutSec: 5,
      maxReturnRows: 100,
      maxAffectedRows: 0,
      outputFields: ['id'],
      testStatus: 'passed',
      testedStamp: 'rev-tested',
      testedRevisionId: 'rev-tested',
      revisionId: 'rev-tested',
      testCurrent: true,
      lastTest: null,
      createdAt: '2026-10-13T00:00:00Z',
      updatedAt: '2026-10-13T00:00:00Z',
      published: false,
      publishedRevisionId: null,
      publishedAt: null,
      publishedContract: null,
      callUrl: null,
      ...overrides,
    }
  }

  it('immediately applies successful publish receipt to endpoint online snapshot', () => {
    const ep = makeEndpoint()
    const receipt: PublishResult = {
      ok: true,
      blocked: false,
      message: '发布成功',
      callUrl: 'POST http://127.0.0.1:18080/api/open/demo/test',
      revisionId: 'rev-tested',
      publishedRevisionId: 'rev-tested',
      publishedAt: '2026-10-13T07:15:00Z',
      publishedContract: {
        revisionId: 'rev-tested',
        method: 'POST',
        path: '/test',
        contentType: 'application/json',
        jsonExample: '{"id": 1}',
        params: [{ name: 'id', type: 'integer', required: true, sourceKey: 'id' }],
      },
      blockReasons: [],
      requestId: 'req-1',
    }

    const updated = applyPublishReceiptToState(ep, receipt)
    expect(updated.published).toBe(true)
    expect(updated.publishedRevisionId).toBe('rev-tested')
    expect(updated.publishedAt).toBe('2026-10-13T07:15:00Z')
    expect(updated.callUrl).toBe('POST http://127.0.0.1:18080/api/open/demo/test')
    expect(updated.publishedContract?.revisionId).toBe('rev-tested')
    expect(updated.revisionId).toBe('rev-tested')
  })

  it('does not apply receipt if ok is false', () => {
    const ep = makeEndpoint()
    const receipt: PublishResult = {
      ok: false,
      blocked: true,
      message: '发布被阻止',
      blockReasons: [{ code: 'TEST_REQUIRED', message: '请先测试' }],
    }
    const updated = applyPublishReceiptToState(ep, receipt)
    expect(updated.published).toBe(false)
    expect(updated.publishedContract).toBeNull()
  })

  it('extracts published snapshot and manages invocation confirmations', async () => {
    const ep = makeEndpoint()
    expect(publishedSnapshot(ep)).toBeNull()
    ep.published = true
    ep.publishedContract = {
      revisionId: 'r1', method: 'POST', path: '/test', contentType: 'application/json', jsonExample: '{}', params: []
    }
    expect(publishedSnapshot(ep)?.revisionId).toBe('r1')
    expect(editorPrimaryAction(false, false, false)).toBe('save-test')
    expect(editorPrimaryAction(true, true, false)).toBe('save-test')
    expect(editorPrimaryAction(true, false, false)).toBe('test')
    expect(editorPrimaryAction(true, false, true)).toBe('publish')

    const target = captureInvocation(1, ep.publishedContract, '/test', { a: 1 })
    expect(invocationIsCurrent(target, 1, ep.publishedContract)).toBe(true)
    expect(invocationIsCurrent(target, 2, ep.publishedContract)).toBe(false)
    expect(await confirmInvocation(target, Promise.resolve(false), () => ({ session: 1, contract: ep.publishedContract ?? null }))).toBe('cancelled')
    expect(await confirmInvocation(target, Promise.resolve(true), () => ({ session: 1, contract: ep.publishedContract ?? null }))).toBe('confirmed')
  })

  describe('classifyPublishReceipt', () => {
    it('classifies valid receipt as success', () => {
      const res = classifyPublishReceipt({
        ok: true,
        blocked: false,
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/test',
        publishedRevisionId: 'rev-1',
        publishedContract: {
          revisionId: 'rev-1',
          method: 'POST',
          path: '/test',
          contentType: 'application/json',
          jsonExample: '{}',
          params: [],
        },
      }, 'rev-1')
      expect(res.type).toBe('success')
    })

    it('classifies receipt missing callUrl or mismatching target as unconfirmed', () => {
      const noUrl = classifyPublishReceipt({
        ok: true,
        blocked: false,
        publishedRevisionId: 'rev-1',
        publishedContract: {
          revisionId: 'rev-1',
          method: 'POST',
          path: '/test',
          contentType: 'application/json',
          jsonExample: '{}',
          params: [],
        },
      }, 'rev-1')
      expect(noUrl.type).toBe('unconfirmed')

      const mismatch = classifyPublishReceipt({
        ok: true,
        blocked: false,
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/test',
        publishedRevisionId: 'rev-2',
        publishedContract: {
          revisionId: 'rev-2',
          method: 'POST',
          path: '/test',
          contentType: 'application/json',
          jsonExample: '{}',
          params: [],
        },
      }, 'rev-1')
      expect(mismatch.type).toBe('unconfirmed')
    })

    it('classifies conflict code as conflict', () => {
      const res = classifyPublishReceipt({
        ok: false,
        blocked: true,
        code: 'PUBLISH_REVISION_CONFLICT',
        expectedRevisionId: 'rev-A',
        currentRevisionId: 'rev-B',
        message: '接口草稿已变化',
      })
      expect(res.type).toBe('conflict')
      if (res.type === 'conflict') {
        expect(res.expectedRevisionId).toBe('rev-A')
        expect(res.currentRevisionId).toBe('rev-B')
      }
    })

    it('classifies blocked reasons as blocked', () => {
      const res = classifyPublishReceipt({
        ok: false,
        blocked: true,
        blockReasons: [{ code: 'TEST_REQUIRED', message: '尚未通过测试' }],
      })
      expect(res.type).toBe('blocked')
    })

    it('classifies corrupted / malformed 200 response as unconfirmed', () => {
      const emptyRes = classifyPublishReceipt({ ok: false, blocked: false, message: '发布响应无法识别' })
      expect(emptyRes.type).toBe('unconfirmed')

      const missingContractRes = classifyPublishReceipt({ ok: true, blocked: false })
      expect(missingContractRes.type).toBe('unconfirmed')
    })

    it('applyPublishReceiptToState backfills endpoint.revisionNumber and testedRevisionNumber when revisionId matches', () => {
      const ep: Endpoint = makeEndpoint({
        revisionId: 'rev-target',
        revisionNumber: null,
        testedRevisionId: 'rev-target',
        testedRevisionNumber: null,
      })
      const receipt: PublishResult = {
        ok: true,
        blocked: false,
        message: '发布成功',
        blockReasons: [],
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/test',
        revisionId: 'rev-target',
        publishedRevisionId: 'rev-target',
        publishedRevisionNumber: 1,
        publishedAt: '2026-10-17T12:00:00Z',
        publishedContract: {
          revisionId: 'rev-target',
          revisionNumber: 1,
          method: 'POST',
          path: '/test',
          contentType: 'application/json',
          jsonExample: '{}',
          params: [],
        },
      }
      const updated = applyPublishReceiptToState(ep, receipt)
      expect(updated.published).toBe(true)
      expect(updated.publishedRevisionNumber).toBe(1)
      expect(updated.revisionNumber).toBe(1)
      expect(updated.testedRevisionNumber).toBe(1)
      expect(updated.publishedContract?.revisionNumber).toBe(1)
    })
  })

  describe('reconcileDraftBaseline', () => {
    it('detects external draft change, updates savedStamp and returns conflict', () => {
      const epA = makeEndpoint({ revisionId: 'rev-A' })
      const epB = makeEndpoint({ revisionId: 'rev-B', sql: 'SELECT 2' })
      const stampA = 'stamp-A'
      const execA = 'exec-A'

      const result = reconcileDraftBaseline(epA, epB, stampA, execA)
      expect(result.hasExternalDraftChange).toBe(true)
      expect(result.newSavedStamp).not.toBe(stampA)
      expect(result.conflictMessage).toContain('服务端草稿已由其他操作更新')
      expect(result.conflictMessage).not.toContain('版本号待同步')
    })

    it('reconcileDraftBaseline uses fresh revisionNumber vN when present, clean message when null', () => {
      const epA = makeEndpoint({ revisionId: 'rev-A' })
      const epFreshNull = makeEndpoint({ revisionId: 'rev-B', revisionNumber: null })
      const resNull = reconcileDraftBaseline(epA, epFreshNull, 's', 'e')
      expect(resNull.conflictMessage).toBe('检测到服务端草稿已由其他操作更新。本地输入已保留为未保存修改，请重新加载确认，禁止直接发布。')

      const epFreshV2 = makeEndpoint({ revisionId: 'rev-C', revisionNumber: 2 })
      const resV2 = reconcileDraftBaseline(epA, epFreshV2, 's', 'e')
      expect(resV2.conflictMessage).toContain('（修订：v2）')
    })

    it('keeps existing baseline when server draft revision is unchanged', () => {
      const epA = makeEndpoint({ revisionId: 'rev-A' })
      const epSame = makeEndpoint({ revisionId: 'rev-A', published: true })
      const stampA = 'stamp-A'
      const execA = 'exec-A'

      const result = reconcileDraftBaseline(epA, epSame, stampA, execA)
      expect(result.hasExternalDraftChange).toBe(false)
      expect(result.newSavedStamp).toBe(stampA)
    })

    it('detects external draft change when revisionId is identical but rowVersion advances (e.g. name or testInput updated)', () => {
      const epA = makeEndpoint({
        revisionId: 'rev-A',
        rowVersion: 7,
        name: '订单查询A',
        testInput: { payload: { id: 1 }, headers: {}, query: {} },
      })
      const epB = makeEndpoint({
        revisionId: 'rev-A',
        rowVersion: 8,
        name: '订单查询B',
        testInput: { payload: { id: 2 }, headers: {}, query: {} },
      })

      const result = reconcileDraftBaseline(epA, epB, 'stamp-A', 'exec-A')
      expect(result.hasExternalDraftChange).toBe(true)
      expect(result.conflictMessage).toContain('服务端草稿已由其他操作更新')
    })
  })

  describe('evaluateOnlineSyncStatus', () => {
    it('returns clean sync when running revision matches target', () => {
      const fresh = makeEndpoint({
        published: true,
        publishedRevisionId: 'rev-A',
        publishedContract: {
          revisionId: 'rev-A', method: 'POST', path: '/test', contentType: 'application/json', jsonExample: '{}', params: []
        }
      })
      const evalRes = evaluateOnlineSyncStatus({ targetRevisionId: 'rev-A', freshEndpoint: fresh })
      expect(evalRes.syncWarning).toBe('')
      expect(evalRes.isTargetConfirmedOnline).toBe(true)
    })

    it('warns when online revision has changed subsequently', () => {
      const fresh = makeEndpoint({
        published: true,
        publishedRevisionId: 'rev-B',
        publishedContract: {
          revisionId: 'rev-B', method: 'POST', path: '/test', contentType: 'application/json', jsonExample: '{}', params: []
        }
      })
      const evalRes = evaluateOnlineSyncStatus({ targetRevisionId: 'rev-A', freshEndpoint: fresh })
      expect(evalRes.syncWarning).toContain('线上版本已随后变更')
      expect(evalRes.syncWarning).toContain('本次已成功发布')
      expect(evalRes.isTargetConfirmedOnline).toBe(false)
    })

    it('explicitly warns when online endpoint is currently offline', () => {
      const fresh = makeEndpoint({ published: false, publishedContract: null })
      const evalRes = evaluateOnlineSyncStatus({ targetRevisionId: 'rev-A', freshEndpoint: fresh })
      expect(evalRes.syncWarning).toContain('线上接口当前已下线，本次已成功发布')
      expect(evalRes.isTargetConfirmedOnline).toBe(false)
    })

    it('confirms target revision online after unconfirmed query, taking real vN from fresh running contract instead of 版本号待同步', () => {
      const fresh = makeEndpoint({
        published: true,
        publishedRevisionId: 'rev-A',
        publishedRevisionNumber: 1,
        publishedContract: {
          revisionId: 'rev-A', revisionNumber: 1, method: 'POST', path: '/test', contentType: 'application/json', jsonExample: '{}', params: []
        }
      })
      // targetRevisionNumber is null before publish
      const evalRes = evaluateOnlineSyncStatus({
        targetRevisionId: 'rev-A',
        targetRevisionNumber: null,
        freshEndpoint: fresh,
        isUnconfirmedQuery: true,
      })
      expect(evalRes.notice).toBe('已确认目标修订 v1 当前已上线')
      expect(evalRes.notice).not.toContain('版本号待同步')
      expect(evalRes.isTargetConfirmedOnline).toBe(true)
    })

    it('warns offline without 版本号待同步 when unconfirmed query has unnumbered target draft', () => {
      const fresh = makeEndpoint({ published: false, publishedContract: null })
      const evalRes = evaluateOnlineSyncStatus({
        targetRevisionId: 'rev-target-draft',
        targetRevisionNumber: null,
        freshEndpoint: fresh,
        isUnconfirmedQuery: true,
      })
      expect(evalRes.syncWarning).toContain('未检测到目标修订 草稿 上线')
      expect(evalRes.syncWarning).not.toContain('版本号待同步')
      expect(evalRes.isTargetConfirmedOnline).toBe(false)
    })

    it('warns mismatch without 版本号待同步 when unconfirmed query has unnumbered target draft and online is v1', () => {
      const fresh = makeEndpoint({
        published: true,
        publishedRevisionId: 'rev-B',
        publishedRevisionNumber: 1,
        publishedContract: {
          revisionId: 'rev-B',
          revisionNumber: 1,
          method: 'POST',
          path: '/test',
          contentType: 'application/json',
          jsonExample: '{}',
          params: [],
        },
      })
      const evalRes = evaluateOnlineSyncStatus({
        targetRevisionId: 'rev-target-draft',
        targetRevisionNumber: null,
        freshEndpoint: fresh,
        isUnconfirmedQuery: true,
      })
      expect(evalRes.syncWarning).toContain('线上当前运行修订为 v1，与待确认目标 草稿 不一致')
      expect(evalRes.syncWarning).not.toContain('版本号待同步')
      expect(evalRes.isTargetConfirmedOnline).toBe(false)
    })
  })


  describe('PublishCoordinator async coordination regressions', () => {
    interface StateContainer {
      endpoint: Endpoint | null
      form: EndpointInput
      savedStamp: string
      savedExecutionStamp: string
      publishedContract: any
      publishedAddress: string
      publishSyncWarning: string
      publishUnconfirmed: boolean
      unconfirmedTargetRevisionId: string
      refreshStateBusy: boolean
      busy: string
      conflict: boolean
      conflictType: 'save' | 'publish'
      notice: string
      errors: string[]
      errorModalOpen: boolean
      session: number
    }

    function createTestCoordinator(initialEndpoint: Endpoint, apiMocks: {
      publishEndpoint?: (appId: string, id: string, rev: string) => Promise<PublishResult>
      getEndpoint?: (appId: string, id: string) => Promise<Endpoint>
    }) {
      const state: StateContainer = {
        endpoint: initialEndpoint,
        form: {
          name: initialEndpoint.name,
          path: initialEndpoint.path,
          method: initialEndpoint.method,
          datasourceId: initialEndpoint.datasourceId,
          jsonExample: initialEndpoint.jsonExample || '',
          params: initialEndpoint.params,
          sql: initialEndpoint.sql,
          timeoutSec: initialEndpoint.timeoutSec,
          maxReturnRows: initialEndpoint.maxReturnRows,
          maxAffectedRows: initialEndpoint.maxAffectedRows,
          responseEncoding: 'legacy',
          responseShape: 'rows',
          responseTemplate: '',
          successCode: '0000',
          successMessage: '成功',
          failureCode: '9999',
          failureMessage: '失败',
        },
        savedStamp: 'stamp-initial',
        savedExecutionStamp: 'exec-initial',
        publishedContract: initialEndpoint.publishedContract,
        publishedAddress: initialEndpoint.callUrl || '',
        publishSyncWarning: '',
        publishUnconfirmed: false,
        unconfirmedTargetRevisionId: '',
        refreshStateBusy: false,
        busy: '',
        conflict: false,
        conflictType: 'save',
        notice: '',
        errors: [],
        errorModalOpen: false,
        session: 1,
      }

      const coordinator = new PublishCoordinator({
        getApp: () => ({ id: 'app-1', code: 'demo' }),
        getEndpoint: () => state.endpoint,
        setEndpoint: (ep) => { state.endpoint = ep },
        getForm: () => state.form,
        getSavedStamp: () => state.savedStamp,
        setSavedStamp: (s) => { state.savedStamp = s },
        getSavedExecutionStamp: () => state.savedExecutionStamp,
        setSavedExecutionStamp: (s) => { state.savedExecutionStamp = s },
        isDirty: () => state.savedStamp !== 'stamp-initial',
        isTestedSaved: () => true,
        getSession: () => state.session,
        setBusy: (b) => { state.busy = b },
        getBusy: () => state.busy,
        setRefreshBusy: (b) => { state.refreshStateBusy = b },
        getRefreshBusy: () => state.refreshStateBusy,
        setPublishedContract: (c) => { state.publishedContract = c },
        setPublishedAddress: (a) => { state.publishedAddress = a },
        setNotice: (n) => { state.notice = n },
        setErrors: (errs) => { state.errors = errs },
        setErrorModalOpen: (open) => { state.errorModalOpen = open },
        setConflict: (c, type) => { state.conflict = c; if (type) state.conflictType = type },
        setPublishSyncWarning: (w) => { state.publishSyncWarning = w },
        setPublishUnconfirmed: (u, targetRev) => {
          state.publishUnconfirmed = u
          state.unconfirmedTargetRevisionId = targetRev || ''
        },
        api: {
          publishEndpoint: apiMocks.publishEndpoint || vi.fn(),
          getEndpoint: apiMocks.getEndpoint || vi.fn(),
        },
      })

      return { state, coordinator }
    }

    it('Regression 1: POST success, GET fail preserves success receipt and sets sync warning', async () => {
      const ep = makeEndpoint({ revisionId: 'rev-A', testedRevisionId: 'rev-A' })
      const receipt: PublishResult = {
        ok: true,
        blocked: false,
        message: '发布成功',
        blockReasons: [],
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/test',
        revisionId: 'rev-A',
        publishedRevisionId: 'rev-A',
        publishedAt: '2026-10-13T07:15:00Z',
        publishedContract: {
          revisionId: 'rev-A', method: 'POST', path: '/test', contentType: 'application/json', jsonExample: '{}', params: []
        },
      }

      const publishEndpoint = vi.fn().mockResolvedValue(receipt)
      const getEndpoint = vi.fn().mockRejectedValue(new Error('GET timeout'))

      const { state, coordinator } = createTestCoordinator(ep, { publishEndpoint, getEndpoint })

      await coordinator.publish()

      expect(publishEndpoint).toHaveBeenCalledTimes(1)
      expect(getEndpoint).toHaveBeenCalledTimes(1)
      // Success receipt immediately in effect
      expect(state.publishedContract?.revisionId).toBe('rev-A')
      expect(state.publishedAddress).toContain('/test')
      expect(state.notice).toContain('发布成功')
      // Warning set due to GET failure
      expect(state.publishSyncWarning).toContain('发布已成功（快照及调用地址已生效），但最新详情状态刷新失败')
      // Busy cleared
      expect(state.busy).toBe('')
    })

    it('Regression 2: Re-query only sends GET and does not wipe publish success upon failure', async () => {
      const ep = makeEndpoint({ revisionId: 'rev-A', published: true, publishedRevisionId: 'rev-A' })
      const publishEndpoint = vi.fn()
      const getEndpoint = vi.fn().mockRejectedValue(new Error('Network offline'))

      const { state, coordinator } = createTestCoordinator(ep, { publishEndpoint, getEndpoint })
      state.notice = '发布成功'
      state.publishedContract = { revisionId: 'rev-A', method: 'POST', path: '/test', contentType: 'application/json', jsonExample: '{}', params: [] }

      await coordinator.refreshOnlineState()

      // MUST NOT call publishEndpoint!
      expect(publishEndpoint).not.toHaveBeenCalled()
      expect(getEndpoint).toHaveBeenCalledTimes(1)
      // Original notice is NOT wiped
      expect(state.notice).toBe('发布成功')
      // Warning reflects refresh failure
      expect(state.publishSyncWarning).toContain('查询状态失败')
      expect(state.publishedContract?.revisionId).toBe('rev-A')
    })

    it('Regression 3: Mutual exclusion during GET prevents concurrent save/publish', async () => {
      const ep = makeEndpoint({ revisionId: 'rev-A', testedRevisionId: 'rev-A' })
      let resolveGet: (v: Endpoint) => void
      const getPromise = new Promise<Endpoint>((resolve) => { resolveGet = resolve })

      const publishEndpoint = vi.fn().mockResolvedValue({
        ok: true,
        blocked: false,
        message: '发布成功',
        blockReasons: [],
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/test',
        publishedRevisionId: 'rev-A',
        publishedContract: { revisionId: 'rev-A', method: 'POST', path: '/test', contentType: 'application/json', jsonExample: '{}', params: [] },
      })
      const getEndpoint = vi.fn().mockReturnValue(getPromise)

      const { state, coordinator } = createTestCoordinator(ep, { publishEndpoint, getEndpoint })

      const pubPromise = coordinator.publish()
      // While GET is pending, busy should be 'publish'
      expect(state.busy).toBe('publish')

      // Attempting concurrent refresh should be blocked
      await coordinator.refreshOnlineState()
      expect(getEndpoint).toHaveBeenCalledTimes(1)

      resolveGet!(makeEndpoint({ revisionId: 'rev-A', published: true, publishedRevisionId: 'rev-A' }))
      await pubPromise
      expect(state.busy).toBe('')
    })

    it('Regression 4: External draft change during GET prevents silent publish of B and marks conflict', async () => {
      const epA = makeEndpoint({ revisionId: 'rev-A', testedRevisionId: 'rev-A' })
      const epB = makeEndpoint({ revisionId: 'rev-B', testedRevisionId: 'rev-B', sql: 'SELECT 999' })

      const publishEndpoint = vi.fn().mockResolvedValue({
        ok: true,
        blocked: false,
        message: '发布成功',
        blockReasons: [],
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/test',
        publishedRevisionId: 'rev-A',
        publishedContract: { revisionId: 'rev-A', method: 'POST', path: '/test', contentType: 'application/json', jsonExample: '{}', params: [] },
      })
      const getEndpoint = vi.fn().mockResolvedValue(epB) // Server draft changed to B!

      const { state, coordinator } = createTestCoordinator(epA, { publishEndpoint, getEndpoint })

      await coordinator.publish()

      // Server baseline updated to B's stamp
      expect(state.conflict).toBe(true)
      expect(state.errorModalOpen).toBe(true)
      expect(state.errors[0]).toContain('服务端草稿已由其他操作更新')
    })

    it('Regression 5: Uses fresh online snapshot as source of truth without mixing old callUrl', async () => {
      const epA = makeEndpoint({ revisionId: 'rev-A', testedRevisionId: 'rev-A' })
      const receipt: PublishResult = {
        ok: true,
        blocked: false,
        message: '发布成功',
        blockReasons: [],
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/old-path',
        publishedRevisionId: 'rev-A',
        publishedContract: { revisionId: 'rev-A', method: 'POST', path: '/old-path', contentType: 'application/json', jsonExample: '{}', params: [] },
      }
      const freshB = makeEndpoint({
        revisionId: 'rev-A',
        published: true,
        publishedRevisionId: 'rev-B',
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/new-path',
        publishedContract: { revisionId: 'rev-B', method: 'POST', path: '/new-path', contentType: 'application/json', jsonExample: '{}', params: [] },
      })

      const publishEndpoint = vi.fn().mockResolvedValue(receipt)
      const getEndpoint = vi.fn().mockResolvedValue(freshB)

      const { state, coordinator } = createTestCoordinator(epA, { publishEndpoint, getEndpoint })

      await coordinator.publish()

      // Published address and contract MUST reflect freshB (new-path), NOT old receipt callUrl
      expect(state.publishedAddress).toContain('/new-path')
      expect(state.publishedContract?.path).toBe('/new-path')
      expect(state.publishSyncWarning).toContain('线上版本已随后变更')
    })

    it('Regression 6: POST unknown/timeout enters unconfirmed state and re-query verifies target revision', async () => {
      const epA = makeEndpoint({ revisionId: 'rev-A', testedRevisionId: 'rev-A' })
      const publishEndpoint = vi.fn().mockRejectedValue(new TypeError('Failed to fetch (timeout)'))
      let getFresh = makeEndpoint({
        revisionId: 'rev-A',
        published: true,
        publishedRevisionId: 'rev-A',
        publishedContract: { revisionId: 'rev-A', method: 'POST', path: '/test', contentType: 'application/json', jsonExample: '{}', params: [] },
      })
      const getEndpoint = vi.fn().mockImplementation(() => Promise.resolve(getFresh))

      const { state, coordinator } = createTestCoordinator(epA, { publishEndpoint, getEndpoint })

      await coordinator.publish()

      // Result unconfirmed
      expect(state.publishUnconfirmed).toBe(true)
      expect(state.unconfirmedTargetRevisionId).toBe('rev-A')
      expect(state.publishSyncWarning).toContain('发布结果暂未确认')

      // Clicking refreshOnlineState to check target revision
      await coordinator.refreshOnlineState()

      // Target was online, confirms target revision online!
      expect(state.publishUnconfirmed).toBe(false)
      expect(state.notice).toContain('已确认目标修订')
    })

    it('Regression 7: Corrupted / unrecognizable 200 receipt enters unconfirmed instead of error modal', async () => {
      const epA = makeEndpoint({ revisionId: 'rev-A', testedRevisionId: 'rev-A' })
      const malformedReceipt: PublishResult = {
        ok: false,
        blocked: false,
        message: '发布响应无法识别',
        blockReasons: [],
      }

      const publishEndpoint = vi.fn().mockResolvedValue(malformedReceipt)
      const getEndpoint = vi.fn()

      const { state, coordinator } = createTestCoordinator(epA, { publishEndpoint, getEndpoint })

      await coordinator.publish()

      // Should NOT pop open explicit block error modal
      expect(state.errorModalOpen).toBe(false)
      // Should enter unconfirmed state
      expect(state.publishUnconfirmed).toBe(true)
      expect(state.unconfirmedTargetRevisionId).toBe('rev-A')
      expect(state.publishSyncWarning).toContain('无法识别')
    })

    it('Regression 8: Page / route switch late response protection discards late arrivals', async () => {
      const epA = makeEndpoint({ revisionId: 'rev-A', testedRevisionId: 'rev-A' })
      let resolvePublish: (v: PublishResult) => void
      const publishPromise = new Promise<PublishResult>((resolve) => { resolvePublish = resolve })

      const publishEndpoint = vi.fn().mockReturnValue(publishPromise)
      const getEndpoint = vi.fn()

      const { state, coordinator } = createTestCoordinator(epA, { publishEndpoint, getEndpoint })

      const p = coordinator.publish()

      // User navigates away: session increments
      state.session = 2

      // Late response arrives
      resolvePublish!({
        ok: true,
        blocked: false,
        message: '发布成功',
        blockReasons: [],
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/test',
        publishedRevisionId: 'rev-A',
        publishedContract: { revisionId: 'rev-A', method: 'POST', path: '/test', contentType: 'application/json', jsonExample: '{}', params: [] },
      })
      await p

      // State of session 2 should NOT be mutated with session 1's results
      expect(state.publishedContract).toBeNull()
      expect(state.notice).toBe('')
    })

    it('Regression 9: Page A publish GET fail -> external save & test B (new path) -> Page A re-queries: enters conflict and prevents publishing B', async () => {
      const epA = makeEndpoint({ revisionId: 'rev-A', testedRevisionId: 'rev-A', path: '/test-a' })
      const receiptA: PublishResult = {
        ok: true,
        blocked: false,
        message: '发布成功',
        blockReasons: [],
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/test-a',
        publishedRevisionId: 'rev-A',
        publishedContract: { revisionId: 'rev-A', method: 'POST', path: '/test-a', contentType: 'application/json', jsonExample: '{}', params: [] },
      }

      // 1. Page A publish succeeds, but GET fails
      const publishEndpoint = vi.fn().mockResolvedValue(receiptA)
      let getMock = vi.fn().mockRejectedValue(new Error('GET failed'))

      const { state, coordinator } = createTestCoordinator(epA, {
        publishEndpoint,
        getEndpoint: (appId, id) => getMock(appId, id),
      })

      await coordinator.publish()
      expect(state.publishSyncWarning).toContain('发布已成功（快照及调用地址已生效），但最新详情状态刷新失败')
      expect(state.conflict).toBe(false)

      // 2. Meanwhile on server, another user saved and tested draft B with changed path
      const epB = makeEndpoint({
        revisionId: 'rev-B',
        testedRevisionId: 'rev-B',
        path: '/test-b-new-path',
        sql: 'SELECT 42 AS val',
        published: true,
        publishedRevisionId: 'rev-A',
      })
      getMock = vi.fn().mockResolvedValue(epB)

      // 3. User on Page A clicks "重新查询状态"
      await coordinator.refreshOnlineState()

      // 4. Must enter conflict and update baseline!
      expect(state.conflict).toBe(true)
      expect(state.conflictType).toBe('publish')
      expect(state.errorModalOpen).toBe(true)
      expect(state.errors[0]).toContain('服务端草稿已由其他操作更新')

      // User's local form A is preserved!
      expect(state.form.path).toBe('/test-a')

      // 5. User attempts to publish again while in conflict: must be blocked!
      const canPublish = await coordinator.publish()
      expect(canPublish).toBe(false)
      // Must not send another publish for B!
      expect(publishEndpoint).toHaveBeenCalledTimes(1)
    })

    it('Regression 10: resetSession resets lastSuccessReceipt, unconfirmedTargetRevisionId, and clears refreshBusy', async () => {
      const epA = makeEndpoint({ revisionId: 'rev-A', testedRevisionId: 'rev-A' })
      let resolveGet: (v: Endpoint) => void
      const getPromise = new Promise<Endpoint>(resolve => { resolveGet = resolve })

      const publishEndpoint = vi.fn()
      const getEndpoint = vi.fn().mockReturnValue(getPromise)

      const { state, coordinator } = createTestCoordinator(epA, { publishEndpoint, getEndpoint })

      // Start a refresh on session 1
      const refreshP = coordinator.refreshOnlineState()
      expect(state.refreshStateBusy).toBe(true)

      // User switches endpoint / route: session increments and resetSession is called
      state.session = 2
      coordinator.resetSession()

      expect(state.refreshStateBusy).toBe(false)
      expect(coordinator.lastSuccessReceipt).toBeNull()
      expect(coordinator.unconfirmedTargetRevisionId).toBe('')

      // Now late GET from old session arrives
      resolveGet!(makeEndpoint({ revisionId: 'rev-A', published: true, publishedRevisionId: 'rev-A' }))
      await refreshP

      // Late GET must NOT re-enable refreshBusy or leave it stuck
      expect(state.refreshStateBusy).toBe(false)
    })

    it('Regression 11: classifyPublishReceipt treats incomplete contract (only revisionId) as unconfirmed and releases busy', async () => {
      const epA = makeEndpoint({ revisionId: 'rev-A', testedRevisionId: 'rev-A' })
      const invalidReceipt: PublishResult = {
        ok: true,
        blocked: false,
        message: '发布成功',
        blockReasons: [],
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/test',
        publishedRevisionId: 'rev-A',
        // Incomplete contract: missing method, path, params
        publishedContract: { revisionId: 'rev-A' } as any,
      }

      const publishEndpoint = vi.fn().mockResolvedValue(invalidReceipt)
      const getEndpoint = vi.fn()

      const { state, coordinator } = createTestCoordinator(epA, { publishEndpoint, getEndpoint })

      const pubResult = await coordinator.publish()

      expect(pubResult).toBe(false)
      expect(state.busy).toBe('')
      expect(state.publishUnconfirmed).toBe(true)
      expect(coordinator.unconfirmedTargetRevisionId).toBe('rev-A')
      expect(state.publishedContract).toBeNull()
    })

    it('Regression 12: classifyPublishReceipt treats malformed params (e.g. params: [null]) as unconfirmed and releases busy', async () => {
      const epA = makeEndpoint({ revisionId: 'rev-A', testedRevisionId: 'rev-A' })
      const malformedReceipt: PublishResult = {
        ok: true,
        blocked: false,
        message: '发布成功',
        blockReasons: [],
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/test',
        publishedRevisionId: 'rev-A',
        publishedContract: {
          revisionId: 'rev-A',
          method: 'POST',
          path: '/test',
          contentType: 'application/json',
          jsonExample: '{}',
          params: [null] as any,
        },
      }

      const publishEndpoint = vi.fn().mockResolvedValue(malformedReceipt)
      const getEndpoint = vi.fn()

      const { state, coordinator } = createTestCoordinator(epA, { publishEndpoint, getEndpoint })

      const pubResult = await coordinator.publish()

      expect(pubResult).toBe(false)
      expect(state.busy).toBe('')
      expect(state.publishUnconfirmed).toBe(true)
      expect(getEndpoint).not.toHaveBeenCalled()
    })

    it('Regression 13: Same revisionId with rowVersion 7->8 (name/testInput changed) enters conflict on both refreshOnlineState and post-publish GET without pairing old form with new rowVersion', async () => {
      const epA = makeEndpoint({
        revisionId: 'rev-A',
        testedRevisionId: 'rev-A',
        rowVersion: 7,
        name: '本地名称A',
        testInput: { payload: { id: 1 }, headers: {}, query: {} },
      })
      const freshSameRevB = makeEndpoint({
        revisionId: 'rev-A',
        testedRevisionId: 'rev-A',
        rowVersion: 8,
        name: '他人修改名称B',
        testInput: { payload: { id: 2 }, headers: {}, query: {} },
        published: true,
        publishedRevisionId: 'rev-A',
        publishedContract: {
          revisionId: 'rev-A',
          method: 'POST',
          path: '/test',
          contentType: 'application/json',
          jsonExample: '{"id": 1}',
          params: [{ name: 'id', type: 'integer', required: true, sourceKey: 'id' }],
        },
      })

      // Path 1: refreshOnlineState
      const getForRefresh = vi.fn().mockResolvedValue(freshSameRevB)
      const { state: refreshState, coordinator: refreshCoord } = createTestCoordinator(epA, {
        getEndpoint: getForRefresh,
      })

      await refreshCoord.refreshOnlineState()
      expect(refreshState.conflict).toBe(true)
      expect(refreshState.conflictType).toBe('publish')
      expect(refreshState.errorModalOpen).toBe(true)
      expect(refreshState.form.name).toBe('本地名称A')
      expect(refreshState.endpoint?.rowVersion).toBe(7)

      // Path 2: post-publish GET
      const receipt: PublishResult = {
        ok: true,
        blocked: false,
        message: '发布成功',
        blockReasons: [],
        callUrl: 'POST http://127.0.0.1:18080/api/open/demo/test',
        publishedRevisionId: 'rev-A',
        publishedContract: {
          revisionId: 'rev-A',
          method: 'POST',
          path: '/test',
          contentType: 'application/json',
          jsonExample: '{"id": 1}',
          params: [{ name: 'id', type: 'integer', required: true, sourceKey: 'id' }],
        },
      }
      const publishEndpoint = vi.fn().mockResolvedValue(receipt)
      const getForPublish = vi.fn().mockResolvedValue(freshSameRevB)
      const { state: pubState, coordinator: pubCoord } = createTestCoordinator(epA, {
        publishEndpoint,
        getEndpoint: getForPublish,
      })

      await pubCoord.publish()
      expect(pubState.conflict).toBe(true)
      expect(pubState.conflictType).toBe('publish')
      expect(pubState.errorModalOpen).toBe(true)
      expect(pubState.form.name).toBe('本地名称A')
      expect(pubState.endpoint?.rowVersion).toBe(7)
    })
  })
})

describe('savedRevisionIsLive', () => {
  it('只在已发布且已保存修订等于线上修订时为真', () => {
    expect(savedRevisionIsLive(null)).toBe(false)
    expect(savedRevisionIsLive({ published: true, revisionId: 'r2', publishedRevisionId: 'r2' })).toBe(true)
    expect(savedRevisionIsLive({ published: true, revisionId: 'r3', publishedRevisionId: 'r2' })).toBe(false)
    expect(savedRevisionIsLive({ published: false, revisionId: 'r2', publishedRevisionId: 'r2' })).toBe(false)
    expect(savedRevisionIsLive({ published: true, revisionId: undefined as unknown as string, publishedRevisionId: undefined })).toBe(false)
  })
})
