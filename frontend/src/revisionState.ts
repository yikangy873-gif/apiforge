import type { RevisionSummary } from './types'

/**
 * 版本历史与快照说明文案（冻结契约 9、10）。
 * 明确区分当前草稿与发布快照，同时包含旧历史兼容说明。
 */
export const REVISION_HISTORY_DESC =
  '仅发布成功时生成版本快照；保存只更新当前草稿。已有历史记录保留，支持一键安全回退'

/**
 * 回退确认提示文案（冻结契约 9）。
 * 明确告知将覆盖当前草稿并需重新测试，线上版本不变。
 */
export const ROLLBACK_CONFIRM_PROMPT =
  '将覆盖当前草稿，需重新测试后发布；线上版本不变'

/** 直接回退发布确认提示：历史快照会生成新的线上版本并刷新接口缓存。 */
export const ROLLBACK_PUBLISH_CONFIRM_PROMPT =
  '将历史快照直接发布为新的线上版本，并刷新接口缓存；当前线上版本会被替换，确认继续？'

/**
 * 旧数据保留辅助说明（冻结契约 10）。
 */
export const LEGACY_HISTORY_NOTICE = '已有历史记录保留'

/**
 * 判断修订概要行是否为当前草稿（工作副本）。
 * 若显式标记 currentDraft: true，或其 revisionId 匹配当前工作副本 endpoint.revisionId，则为当前草稿。
 */
export function isDraftRevision(
  row: RevisionSummary,
  currentEndpointRevisionId?: string | null,
): boolean {
  if (row.currentDraft) return true
  if (currentEndpointRevisionId && row.revisionId && row.revisionId === currentEndpointRevisionId) {
    return true
  }
  return false
}

/**
 * 判断修订概要行是否具备回退资格（冻结契约 5）。
 * - 历史快照（旧草稿快照、已发布历史快照）：可回退
 * - 线上发布快照（若非当前草稿）：可回退
 * - 当前工作草稿：不可回退（不得允许以任意当前草稿 revisionId 制造“历史回退”）
 * - 无效/空白 revisionId：不可回退
 */
export function canRollbackRevision(
  row: RevisionSummary,
  currentEndpointRevisionId?: string | null,
): boolean {
  if (!row.revisionId || !row.revisionId.trim()) return false
  if (isDraftRevision(row, currentEndpointRevisionId)) return false
  return true
}

export interface RevisionTagItem {
  key: string
  label: string
  type: 'draft' | 'published' | 'history'
}

export interface RevisionRowMeta {
  isCurrentDraft: boolean
  isPublished: boolean
  isHistorySnapshot: boolean
  canRollback: boolean
  tags: RevisionTagItem[]
}

/**
 * 细分修订行的状态元信息与展示标签（冻结契约 4、5、9、10）。
 */
export function classifyRevisionRow(
  row: RevisionSummary,
  currentEndpointRevisionId?: string | null,
): RevisionRowMeta {
  const isCurrentDraft = isDraftRevision(row, currentEndpointRevisionId)
  const isPublished = Boolean(row.published)
  const isHistorySnapshot = !isCurrentDraft && !isPublished
  const canRollback = canRollbackRevision(row, currentEndpointRevisionId)

  const tags: RevisionTagItem[] = []
  if (isPublished) {
    tags.push({ key: 'published', label: '线上运行', type: 'published' })
  }
  if (isCurrentDraft) {
    tags.push({ key: 'draft', label: '当前草稿', type: 'draft' })
  }
  if (isHistorySnapshot) {
    tags.push({ key: 'history', label: '历史快照', type: 'history' })
  }

  return {
    isCurrentDraft,
    isPublished,
    isHistorySnapshot,
    canRollback,
    tags,
  }
}

/**
 * 校验并协调修订历史列表：
 * 严格以服务端返回的权威列表为准，绝不在本地为保存或未发布草稿自造/追加历史快照条目（冻结契约 1、4、8）。
 * 保证 revisionId 唯一性，保留首次出现的记录顺序。
 */
export function reconcileAuthoritativeRevisions(
  authoritativeRows: RevisionSummary[],
): RevisionSummary[] {
  const seen = new Set<string>()
  const result: RevisionSummary[] = []
  for (const row of authoritativeRows) {
    if (!row || !row.revisionId) continue
    if (seen.has(row.revisionId)) continue
    seen.add(row.revisionId)
    result.push(row)
  }
  return result
}

/**
 * 判断操作确认弹窗是否为危险/高风险操作（需红色醒目提示）。
 */
export function isDangerConfirmMessage(message: string): boolean {
  if (!message) return false
  return (
    message.includes('删除') ||
    message.includes('离开') ||
    message.includes('替换') ||
    message.includes('回滚') ||
    message.includes('回退') ||
    message.includes('覆盖当前草稿')
  )
}

/**
 * 根据确认弹窗文案智能匹配确定按钮文案。
 */
export function confirmButtonText(message: string): string {
  if (!message) return '确认执行'
  if (message.includes('删除')) return '确认删除'
  if (message.includes('离开')) return '确认离开'
  if (message.includes('回退') || message.includes('回滚') || message.includes('覆盖当前草稿')) {
    return '确认回退'
  }
  if (message.includes('测试')) return '开始测试'
  return '确认执行'
}

/**
 * 试运行候选版本列表：
 * 左侧显示当前线上版本及保留历史快照（含旧格式历史）。
 * 当前未发布草稿由工作台测试，不作为历史快照试运行候选。
 */
export function trialCandidates(
  rows: RevisionSummary[],
  currentDraftRevisionId?: string | null,
): RevisionSummary[] {
  return rows.filter((r) => Boolean(r && r.revisionId && (r.published || !isDraftRevision(r, currentDraftRevisionId))))
}

/**
 * 默认选中版本：
 * 默认选中线上版本，无线hack时选历史（首个可用快照）。
 */
export function defaultSelectedRevision(candidates: RevisionSummary[]): RevisionSummary | null {
  if (!candidates.length) return null
  const online = candidates.find((c) => c.published)
  return online ?? candidates[0]
}

/**
 * 格式化快照时间：
 * 不要造假版本、发布时间或后端缺失字段；时间不可得则不显示或显示“—”。
 */
export function formatRevisionTime(raw?: string | null): string {
  if (!raw || !raw.trim()) return '—'
  const trimmed = raw.trim()
  if (!/^\d{4}-\d{2}-\d{2}[T\s]\d{2}:\d{2}/.test(trimmed)) return '—'
  const d = new Date(trimmed)
  if (isNaN(d.getTime())) return '—'
  const mon = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  const hour = String(d.getHours()).padStart(2, '0')
  const min = String(d.getMinutes()).padStart(2, '0')
  return `${mon}-${day} ${hour}:${min}`
}
