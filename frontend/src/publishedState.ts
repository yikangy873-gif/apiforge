import type { Endpoint, EndpointInput, PublishResult, HttpMethod } from './types'
import type { PublishedContract } from './publishedContract'
import { endpointStamp, executionStamp } from './stamp'
import { DEFAULT_RESULT_CODES, formatCallAddress } from './open/call'
import { ApiError } from './api/client'
import { validRevisionNumber, revisionVersion, draftBaselineConflictNotice } from './revisionNumber'

/** Published configuration is an independent snapshot, never a projection of the draft. */
export function publishedSnapshot(endpoint: Endpoint): PublishedContract | null {
  if (endpoint.published !== true || !endpoint.publishedContract) return null
  return JSON.parse(JSON.stringify(endpoint.publishedContract)) as PublishedContract
}

/** 已保存修订就是线上版本：再次发布不会产生新版本，按钮应保持禁用。 */
export function savedRevisionIsLive(endpoint: Pick<Endpoint, 'published' | 'revisionId' | 'publishedRevisionId'> | null): boolean {
  return endpoint?.published === true && !!endpoint.revisionId && endpoint.publishedRevisionId === endpoint.revisionId
}

export function editorPrimaryAction(hasEndpoint: boolean, dirty: boolean, tested: boolean): 'save-test' | 'test' | 'publish' {
  if (!hasEndpoint || dirty) return 'save-test'
  return tested ? 'publish' : 'test'
}

export interface InvocationSnapshot {
  session: number
  revisionId: string
  revisionNumber?: number | null
  method: HttpMethod
  path: string
  payload: unknown
}

export function captureInvocation(session: number, contract: PublishedContract, path: string, payload: unknown): InvocationSnapshot {
  return {
    session,
    revisionId: contract.revisionId,
    revisionNumber: validRevisionNumber(contract.revisionNumber),
    method: contract.method,
    path,
    payload: JSON.parse(JSON.stringify(payload)),
  }
}

export function invocationIsCurrent(target: InvocationSnapshot, session: number, contract: PublishedContract | null): boolean {
  return target.session === session && contract !== null && target.revisionId === contract.revisionId
}

export async function confirmInvocation(
  target: InvocationSnapshot,
  confirmation: Promise<boolean>,
  current: () => { session: number; contract: PublishedContract | null },
): Promise<'confirmed' | 'cancelled' | 'changed'> {
  if (!await confirmation) return 'cancelled'
  const latest = current()
  return invocationIsCurrent(target, latest.session, latest.contract) ? 'confirmed' : 'changed'
}

export function configOf(ep: Endpoint): EndpointInput {
  return {
    mode: ep.mode ?? 'script',
    workflow: ep.workflow ? JSON.parse(JSON.stringify(ep.workflow)) : undefined,
    responseMapping: ep.responseMapping === undefined ? undefined : JSON.parse(JSON.stringify(ep.responseMapping)),
    name: ep.name,
    path: ep.path,
    method: ep.method,
    pathMode: ep.pathMode === undefined ? 'prefixed' : ep.pathMode,
    successHttpStatus: ep.successHttpStatus === undefined ? 200 : ep.successHttpStatus,
    transport: ep.transport === undefined ? 'https' : ep.transport,
    datasourceId: ep.datasourceId,
    selectedTables: (ep.selectedTables ?? []).map(table => ({ ...table })),
    jsonExample: ep.jsonExample || '',
    params: ep.params.map(p => ({ ...p })),
    sql: ep.sql,
    timeoutSec: ep.timeoutSec,
    maxReturnRows: ep.maxReturnRows,
    maxAffectedRows: ep.maxAffectedRows,
    responseEncoding: ep.responseEncoding ?? 'legacy',
    responseShape: ep.responseShape ?? 'rows',
    responseTemplate: ep.responseTemplate ?? '',
    responseScript: ep.responseScript ?? '',
    successCode: ep.successCode ?? DEFAULT_RESULT_CODES.successCode,
    successMessage: ep.successMessage ?? DEFAULT_RESULT_CODES.successMessage,
    failureCode: ep.failureCode ?? DEFAULT_RESULT_CODES.failureCode,
    failureMessage: ep.failureMessage ?? DEFAULT_RESULT_CODES.failureMessage,
    agentContext: ep.agentContext
      ? JSON.parse(JSON.stringify(ep.agentContext))
      : (ep.agentContext === null ? null : undefined),
  }
}

export function applyPublishReceiptToState(endpoint: Endpoint, receipt: PublishResult): Endpoint {
  if (!receipt.ok || receipt.blocked) return endpoint
  const cloned: Endpoint = JSON.parse(JSON.stringify(endpoint))
  cloned.published = true
  cloned.publishedRevisionId = receipt.publishedRevisionId || receipt.revisionId || cloned.testedRevisionId || null
  const pubRevNum = validRevisionNumber(receipt.publishedRevisionNumber)
    ?? validRevisionNumber(receipt.revisionNumber)
    ?? (cloned.testedRevisionId === cloned.publishedRevisionId ? validRevisionNumber(cloned.testedRevisionNumber) : null)
  cloned.publishedRevisionNumber = pubRevNum
  if (pubRevNum !== null) {
    const receiptRevId = receipt.publishedRevisionId || receipt.revisionId
    if (receiptRevId && cloned.revisionId && receiptRevId === cloned.revisionId) {
      cloned.revisionNumber = pubRevNum
    }
    if (receiptRevId && cloned.testedRevisionId && receiptRevId === cloned.testedRevisionId) {
      cloned.testedRevisionNumber = pubRevNum
    }
  }
  if (receipt.publishedAt) cloned.publishedAt = receipt.publishedAt
  if (receipt.callUrl) cloned.callUrl = receipt.callUrl
  if (receipt.callUrls) cloned.callUrls = [...receipt.callUrls]
  if (receipt.transport) cloned.transport = receipt.transport
  if (receipt.publishedContract) {
    const contract = JSON.parse(JSON.stringify(receipt.publishedContract))
    if (pubRevNum !== null && validRevisionNumber(contract.revisionNumber) === null) {
      contract.revisionNumber = pubRevNum
    }
    if (receipt.pathMode && !contract.pathMode) contract.pathMode = receipt.pathMode
    if (receipt.successHttpStatus && !contract.successHttpStatus) contract.successHttpStatus = receipt.successHttpStatus
    if (receipt.transport && !contract.transport) contract.transport = receipt.transport
    if (receipt.requestPath && !contract.requestPath) contract.requestPath = receipt.requestPath
    cloned.publishedContract = contract
  }
  return cloned
}

export type PublishReceiptKind =
  | { type: 'success'; receipt: PublishResult }
  | { type: 'conflict'; code: string; message: string; expectedRevisionId?: string; currentRevisionId?: string }
  | { type: 'blocked'; message: string; reasons: string[] }
  | { type: 'unconfirmed'; reason: string }

export function classifyPublishReceipt(
  receipt: Partial<PublishResult> & { ok?: boolean; blocked?: boolean },
  expectedTargetRevisionId?: string,
): PublishReceiptKind {
  if (receipt.code === 'PUBLISH_REVISION_CONFLICT') {
    return {
      type: 'conflict',
      code: receipt.code,
      message: receipt.message || '接口草稿已变化，本次未发布。请重新加载并确认测试版本。',
      expectedRevisionId: receipt.expectedRevisionId,
      currentRevisionId: receipt.currentRevisionId,
    }
  }

  if (receipt.blocked || (receipt.blockReasons && receipt.blockReasons.length > 0)) {
    const reasons = receipt.blockReasons?.map(r => r.message).filter(Boolean) ?? []
    return {
      type: 'blocked',
      message: receipt.message || '发布被拦截',
      reasons: reasons.length ? reasons : [receipt.message || '发布被拦截'],
    }
  }

  if (receipt.ok === true && !receipt.blocked) {
    const pubRev = receipt.publishedRevisionId
    const contract = receipt.publishedContract
    const contractRev = contract?.revisionId
    const callUrl = receipt.callUrl
    const hasContract = !!contract && typeof contract === 'object'
      && typeof contractRev === 'string' && contractRev.trim().length > 0
      && ['GET', 'POST', 'PUT', 'DELETE'].includes(contract.method)
      && typeof contract.path === 'string' && contract.path.trim().length > 0
      && Array.isArray(contract.params)
      && contract.params.every(p => p !== null && typeof p === 'object' && !Array.isArray(p) && typeof (p as any).name === 'string')
    const hasCallUrl = typeof callUrl === 'string' && callUrl.trim().length > 0
    const hasPubRev = typeof pubRev === 'string' && pubRev.trim().length > 0

    if (hasContract && hasCallUrl && hasPubRev) {
      if (!expectedTargetRevisionId || (pubRev === expectedTargetRevisionId && contractRev === expectedTargetRevisionId)) {
        return { type: 'success', receipt: receipt as PublishResult }
      }
    }
  }

  return {
    type: 'unconfirmed',
    reason: receipt.message || '发布回执未包含有效快照或与目标修订不一致，线上结果暂未确认',
  }
}

export interface DraftReconcileResult {
  hasExternalDraftChange: boolean
  conflictMessage?: string
  newSavedStamp: string
  newSavedExecutionStamp: string
}

export function reconcileDraftBaseline(
  currentEndpoint: Endpoint,
  freshEndpoint: Endpoint,
  currentSavedStamp: string,
  currentSavedExecutionStamp: string,
): DraftReconcileResult {
  const freshConfig = configOf(freshEndpoint)
  const freshStamp = endpointStamp(freshConfig)
  const freshExecution = executionStamp(freshConfig)

  if (
    freshEndpoint.revisionId !== currentEndpoint.revisionId ||
    freshEndpoint.rowVersion !== currentEndpoint.rowVersion
  ) {
    return {
      hasExternalDraftChange: true,
      conflictMessage: draftBaselineConflictNotice(freshEndpoint.revisionNumber),
      newSavedStamp: freshStamp,
      newSavedExecutionStamp: freshExecution,
    }
  }

  return {
    hasExternalDraftChange: false,
    newSavedStamp: currentSavedStamp,
    newSavedExecutionStamp: currentSavedExecutionStamp,
  }
}

export interface OnlineSyncEvaluation {
  syncWarning: string
  notice?: string
  isTargetConfirmedOnline: boolean
}

export function evaluateOnlineSyncStatus(options: {
  targetRevisionId: string
  targetRevisionNumber?: number | null
  freshEndpoint: Endpoint
  isUnconfirmedQuery?: boolean
}): OnlineSyncEvaluation {
  const { targetRevisionId, targetRevisionNumber, freshEndpoint, isUnconfirmedQuery } = options

  const validTargetNum = validRevisionNumber(targetRevisionNumber)
  const targetLabel = validTargetNum !== null ? `v${validTargetNum}` : '草稿'

  if (!freshEndpoint.published || !freshEndpoint.publishedContract) {
    return {
      syncWarning: isUnconfirmedQuery
        ? `线上接口当前为下线状态，未检测到目标修订 ${targetLabel} 上线。请核对后决定下一步。`
        : `注意：线上接口当前已下线，本次已成功发布 ${targetLabel}。`,
      isTargetConfirmedOnline: false,
    }
  }

  const runningRevisionId = freshEndpoint.publishedContract.revisionId || freshEndpoint.publishedRevisionId
  const runningRevisionNumber = freshEndpoint.publishedContract.revisionNumber ?? freshEndpoint.publishedRevisionNumber
  const runningLabel = revisionVersion(runningRevisionNumber, runningRevisionId)

  if (runningRevisionId === targetRevisionId) {
    return {
      syncWarning: '',
      notice: isUnconfirmedQuery ? `已确认目标修订 ${runningLabel} 当前已上线` : undefined,
      isTargetConfirmedOnline: true,
    }
  }

  return {
    syncWarning: isUnconfirmedQuery
      ? `线上当前运行修订为 ${runningLabel}，与待确认目标 ${targetLabel} 不一致。请核对后决定下一步。`
      : `注意：线上版本已随后变更（当前运行：${runningLabel}），本次已成功发布 ${targetLabel}。`,
    isTargetConfirmedOnline: false,
  }
}

export interface PublishReceiptRecord {
  targetRevisionId: string
  targetRevisionNumber?: number | null
  publishedAt?: string
  callUrl?: string
  publishedContract?: PublishedContract | null
  requestId?: string
  message: string
}

export interface PublishCoordinatorOptions {
  getApp: () => { id: string; code: string } | null
  getEndpoint: () => Endpoint | null
  setEndpoint: (ep: Endpoint) => void
  getForm: () => EndpointInput
  getSavedStamp: () => string
  setSavedStamp: (stamp: string) => void
  getSavedExecutionStamp: () => string
  setSavedExecutionStamp: (stamp: string) => void
  isDirty: () => boolean
  isTestedSaved: () => boolean
  getSession: () => number
  setBusy: (busy: '' | 'save' | 'test' | 'save-test' | 'publish' | 'rollback' | 'delete') => void
  getBusy: () => string
  setRefreshBusy: (busy: boolean) => void
  getRefreshBusy: () => boolean
  setPublishedContract: (contract: PublishedContract | null) => void
  setPublishedAddress: (address: string) => void
  setNotice: (msg: string) => void
  setErrors: (errs: string[]) => void
  setErrorModalOpen: (open: boolean) => void
  setConflict: (conflict: boolean, type?: 'save' | 'publish') => void
  setPublishSyncWarning: (msg: string) => void
  setPublishUnconfirmed: (unconfirmed: boolean, targetRevisionId?: string, targetRevisionNumber?: number | null) => void
  setLastRequestId?: (id: string) => void
  syncPublished?: (ep: Endpoint) => void
  api: {
    publishEndpoint: (appId: string, endpointId: string, expectedRevisionId: string) => Promise<PublishResult>
    getEndpoint: (appId: string, endpointId: string) => Promise<Endpoint>
  }
}

export class PublishCoordinator {
  private operationSeq = 0
  lastSuccessReceipt: PublishReceiptRecord | null = null
  unconfirmedTargetRevisionId = ''
  unconfirmedTargetRevisionNumber: number | null = null

  constructor(private options: PublishCoordinatorOptions) {}

  resetSession(): void {
    this.lastSuccessReceipt = null
    this.unconfirmedTargetRevisionId = ''
    this.unconfirmedTargetRevisionNumber = null
    this.options.setRefreshBusy(false)
  }

  private isStale(capturedSession: number, capturedSeq: number, capturedEndpointId: string): boolean {
    return (
      capturedSession !== this.options.getSession() ||
      capturedSeq !== this.operationSeq ||
      this.options.getEndpoint()?.id !== capturedEndpointId
    )
  }

  async publish(): Promise<boolean> {
    const ep = this.options.getEndpoint()
    const app = this.options.getApp()
    if (!ep || !app) return false
    if (this.options.getBusy() || this.options.getRefreshBusy()) return false
    if (this.options.isDirty()) return false

    const targetRevisionId = ep.testedRevisionId || ep.revisionId
    const targetRevisionNumber = validRevisionNumber(
      ep.testedRevisionId === ep.revisionId
        ? (ep.testedRevisionNumber ?? ep.revisionNumber)
        : ep.testedRevisionNumber,
    )
    if (!targetRevisionId || !this.options.isTestedSaved() || ep.testedRevisionId !== ep.revisionId) {
      this.options.setErrors(['当前草稿尚未通过测试或已变更，请在工作台测试通过后再发布。'])
      this.options.setErrorModalOpen(true)
      return false
    }

    const capturedSession = this.options.getSession()
    const capturedEndpointId = ep.id
    const targetAppId = app.id
    const capturedSeq = ++this.operationSeq

    this.options.setBusy('publish')
    this.options.setErrors([])
    this.options.setNotice('')
    this.options.setPublishSyncWarning('')
    this.options.setPublishUnconfirmed(false, '', null)

    let published: PublishResult
    try {
      published = await this.options.api.publishEndpoint(targetAppId, capturedEndpointId, targetRevisionId)
    } catch (e: any) {
      if (this.isStale(capturedSession, capturedSeq, capturedEndpointId)) return false

      if (e instanceof ApiError || (e && typeof e === 'object' && 'status' in e)) {
        const status = e.status
        const code = e.code
        if (code === 'PUBLISH_REVISION_CONFLICT' || status === 409) {
          this.options.setConflict(true, 'publish')
          this.options.setErrors([e.message || '接口草稿已变化，本次未发布。请重新加载并确认测试版本。'])
          this.options.setErrorModalOpen(true)
        } else if (status === 400) {
          this.options.setErrors([e.message || '发布请求无效'])
          this.options.setErrorModalOpen(true)
        } else {
          this.unconfirmedTargetRevisionId = targetRevisionId
          this.unconfirmedTargetRevisionNumber = targetRevisionNumber
          this.options.setPublishUnconfirmed(true, targetRevisionId, targetRevisionNumber)
          this.options.setPublishSyncWarning(`发布结果暂未确认（HTTP ${status}）：${e.message || '未知错误'}。请点击「重新查询状态」核对线上版本，请勿重复发布。`)
        }
      } else {
        this.unconfirmedTargetRevisionId = targetRevisionId
        this.unconfirmedTargetRevisionNumber = targetRevisionNumber
        this.options.setPublishUnconfirmed(true, targetRevisionId, targetRevisionNumber)
        const msg = e instanceof Error ? e.message : '网络异常或超时'
        this.options.setPublishSyncWarning(`网络异常或超时，发布结果暂未确认：${msg}。请点击「重新查询状态」核对线上版本，请勿重复发布。`)
      }
      this.options.setBusy('')
      return false
    }

    if (this.isStale(capturedSession, capturedSeq, capturedEndpointId)) return false
    if (published.requestId && this.options.setLastRequestId) {
      this.options.setLastRequestId(published.requestId)
    }

    const classification = classifyPublishReceipt(published, targetRevisionId)
    if (classification.type === 'conflict') {
      this.options.setConflict(true, 'publish')
      this.options.setErrors([classification.message])
      this.options.setErrorModalOpen(true)
      this.options.setBusy('')
      return false
    }

    if (classification.type === 'blocked') {
      this.options.setErrors(classification.reasons)
      this.options.setErrorModalOpen(true)
      this.options.setBusy('')
      return false
    }

    if (classification.type === 'unconfirmed') {
      this.unconfirmedTargetRevisionId = targetRevisionId
      this.unconfirmedTargetRevisionNumber = targetRevisionNumber
      this.options.setPublishUnconfirmed(true, targetRevisionId, targetRevisionNumber)
      this.options.setPublishSyncWarning('服务端返回无法识别的回执，发布结果暂未确认。请点击「重新查询状态」核对线上版本，请勿重复发布。')
      this.options.setBusy('')
      return false
    }

    // 1. Success receipt immediately in effect
    const confirmedTargetRevNum = validRevisionNumber(published.publishedRevisionNumber)
      ?? validRevisionNumber(published.revisionNumber)
      ?? targetRevisionNumber
    this.lastSuccessReceipt = {
      targetRevisionId,
      targetRevisionNumber: confirmedTargetRevNum,
      publishedAt: published.publishedAt,
      callUrl: published.callUrl,
      publishedContract: published.publishedContract,
      requestId: published.requestId,
      message: published.message || '发布成功',
    }
    const receiptAppliedEndpoint = applyPublishReceiptToState(this.options.getEndpoint()!, published)
    this.options.setEndpoint(receiptAppliedEndpoint)

    if (this.options.syncPublished) {
      this.options.syncPublished(receiptAppliedEndpoint)
    } else {
      const contract = publishedSnapshot(receiptAppliedEndpoint)
      this.options.setPublishedContract(contract)
      if (contract) {
        const firstAddr = receiptAppliedEndpoint.callUrls?.[0] ?? receiptAppliedEndpoint.callUrl ?? null
        this.options.setPublishedAddress(formatCallAddress(firstAddr, app.code, contract.path, contract.method, contract.pathMode))
      } else {
        this.options.setPublishedAddress('')
      }
    }

    this.options.setNotice(this.options.isDirty() ? '已发布测试通过的草稿，后续修改仍未保存。' : '发布成功')

    // 2. Refresh endpoint details via GET independently
    try {
      const fresh = await this.options.api.getEndpoint(targetAppId, capturedEndpointId)
      if (this.isStale(capturedSession, capturedSeq, capturedEndpointId)) return true

      // Reconcile draft baseline
      const draftReconcile = reconcileDraftBaseline(
        this.options.getEndpoint()!,
        fresh,
        this.options.getSavedStamp(),
        this.options.getSavedExecutionStamp(),
      )

      this.options.setSavedStamp(draftReconcile.newSavedStamp)
      this.options.setSavedExecutionStamp(draftReconcile.newSavedExecutionStamp)

      if (draftReconcile.hasExternalDraftChange) {
        this.options.setConflict(true, 'publish')
        this.options.setErrors([draftReconcile.conflictMessage!])
        this.options.setErrorModalOpen(true)
      } else {
        // Update endpoint
        this.options.setEndpoint(fresh)
      }

      if (this.options.syncPublished) {
        this.options.syncPublished(fresh)
      } else {
        // Online snapshot and address based solely on fresh
        const freshContract = publishedSnapshot(fresh)
        this.options.setPublishedContract(freshContract)
        if (freshContract && fresh.published) {
          const firstAddr = fresh.callUrls?.[0] ?? fresh.callUrl ?? null
          this.options.setPublishedAddress(formatCallAddress(firstAddr, app.code, freshContract.path, freshContract.method, freshContract.pathMode))
        } else {
          this.options.setPublishedAddress('')
        }
      }

      // Sync warning based on fresh
      const syncEval = evaluateOnlineSyncStatus({
        targetRevisionId,
        targetRevisionNumber: confirmedTargetRevNum,
        freshEndpoint: fresh,
      })
      this.options.setPublishSyncWarning(syncEval.syncWarning)
    } catch (refreshErr: any) {
      if (this.isStale(capturedSession, capturedSeq, capturedEndpointId)) return true
      const msg = refreshErr instanceof Error ? refreshErr.message : '查询失败'
      this.options.setPublishSyncWarning(`发布已成功（快照及调用地址已生效），但最新详情状态刷新失败：${msg}。`)
    } finally {
      if (!this.isStale(capturedSession, capturedSeq, capturedEndpointId)) {
        this.options.setBusy('')
      }
    }

    return true
  }

  async refreshOnlineState(): Promise<void> {
    const ep = this.options.getEndpoint()
    const app = this.options.getApp()
    if (!ep || !app) return
    if (this.options.getBusy() || this.options.getRefreshBusy()) return

    const capturedSession = this.options.getSession()
    const capturedEndpointId = ep.id
    const targetAppId = app.id
    const capturedSeq = ++this.operationSeq
    const unconfirmedTarget = this.unconfirmedTargetRevisionId
    const unconfirmedTargetNum = this.unconfirmedTargetRevisionNumber

    this.options.setRefreshBusy(true)

    try {
      const fresh = await this.options.api.getEndpoint(targetAppId, capturedEndpointId)
      if (this.isStale(capturedSession, capturedSeq, capturedEndpointId)) return

      const prevPublishedRev = this.options.getEndpoint()?.publishedRevisionId

      const draftReconcile = reconcileDraftBaseline(
        this.options.getEndpoint()!,
        fresh,
        this.options.getSavedStamp(),
        this.options.getSavedExecutionStamp(),
      )

      this.options.setSavedStamp(draftReconcile.newSavedStamp)
      this.options.setSavedExecutionStamp(draftReconcile.newSavedExecutionStamp)

      if (draftReconcile.hasExternalDraftChange) {
        this.options.setConflict(true, 'publish')
        this.options.setErrors([draftReconcile.conflictMessage!])
        this.options.setErrorModalOpen(true)
      } else {
        this.options.setEndpoint(fresh)
      }

      if (this.options.syncPublished) {
        this.options.syncPublished(fresh)
      } else {
        const freshContract = publishedSnapshot(fresh)
        this.options.setPublishedContract(freshContract)
        if (freshContract && fresh.published) {
          const firstAddr = fresh.callUrls?.[0] ?? fresh.callUrl ?? null
          this.options.setPublishedAddress(formatCallAddress(firstAddr, app.code, freshContract.path, freshContract.method, freshContract.pathMode))
        } else {
          this.options.setPublishedAddress('')
        }
      }

      if (unconfirmedTarget) {
        const syncEval = evaluateOnlineSyncStatus({
          targetRevisionId: unconfirmedTarget,
          targetRevisionNumber: unconfirmedTargetNum,
          freshEndpoint: fresh,
          isUnconfirmedQuery: true,
        })
        this.options.setPublishUnconfirmed(false, '', null)
        this.unconfirmedTargetRevisionId = ''
        this.unconfirmedTargetRevisionNumber = null
        if (syncEval.isTargetConfirmedOnline) {
          this.options.setPublishSyncWarning('')
          if (syncEval.notice) this.options.setNotice(syncEval.notice)
        } else {
          this.options.setPublishSyncWarning(syncEval.syncWarning)
        }
      } else if (this.lastSuccessReceipt) {
        const syncEval = evaluateOnlineSyncStatus({
          targetRevisionId: this.lastSuccessReceipt.targetRevisionId,
          targetRevisionNumber: this.lastSuccessReceipt.targetRevisionNumber,
          freshEndpoint: fresh,
        })
        this.options.setPublishSyncWarning(syncEval.syncWarning)
      } else {
        this.options.setPublishSyncWarning('')
        if (prevPublishedRev && fresh.publishedRevisionId && prevPublishedRev !== fresh.publishedRevisionId) {
          const freshRevNum = fresh.publishedContract?.revisionNumber ?? fresh.publishedRevisionNumber
          const freshLabel = revisionVersion(freshRevNum, fresh.publishedRevisionId)
          this.options.setNotice(`最新线上状态已更新：当前运行修订为 ${freshLabel}`)
        } else {
          this.options.setNotice('最新线上状态已更新')
        }
      }
    } catch (e: any) {
      if (this.isStale(capturedSession, capturedSeq, capturedEndpointId)) return
      const msg = e instanceof Error ? e.message : '查询失败'
      if (this.lastSuccessReceipt) {
        this.options.setPublishSyncWarning(`发布已成功（快照及调用地址已生效），但重新查询状态失败：${msg}。`)
      } else {
        this.options.setPublishSyncWarning(`查询状态失败：${msg}。`)
      }
    } finally {
      if (!this.isStale(capturedSession, capturedSeq, capturedEndpointId)) {
        this.options.setRefreshBusy(false)
      }
    }
  }
}
