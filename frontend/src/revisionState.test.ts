import { describe, expect, it } from 'vitest'
import {
  REVISION_HISTORY_DESC,
  ROLLBACK_CONFIRM_PROMPT,
  LEGACY_HISTORY_NOTICE,
  isDraftRevision,
  canRollbackRevision,
  classifyRevisionRow,
  reconcileAuthoritativeRevisions,
  isDangerConfirmMessage,
  confirmButtonText,
  trialCandidates,
  defaultSelectedRevision,
  formatRevisionTime,
} from './revisionState'
import type { RevisionSummary } from './types'

describe('revisionState (Task 2)', () => {
  describe('Frozen Contract Constants', () => {
    it('contains exact required copy per Contract 9 & 10', () => {
      // 契约 9: 前端文案：“仅发布成功时生成版本快照；保存只更新当前草稿”
      expect(REVISION_HISTORY_DESC).toContain('仅发布成功时生成版本快照；保存只更新当前草稿')
      // 契约 9: 回退提示：“将覆盖当前草稿，需重新测试后发布；线上版本不变”
      expect(ROLLBACK_CONFIRM_PROMPT).toBe('将覆盖当前草稿，需重新测试后发布；线上版本不变')
      // 契约 10: 旧数据兼容说明：“已有历史记录保留”
      expect(REVISION_HISTORY_DESC).toContain(LEGACY_HISTORY_NOTICE)
      expect(LEGACY_HISTORY_NOTICE).toBe('已有历史记录保留')
    })
  })

  describe('isDraftRevision & canRollbackRevision', () => {
    it('identifies current draft by currentDraft flag or current endpoint revisionId', () => {
      const draftRow: RevisionSummary = {
        revisionId: 'rev-draft-1',
        revisionNumber: 3,
        currentDraft: true,
        published: false,
      }
      expect(isDraftRevision(draftRow, 'rev-draft-1')).toBe(true)
      expect(isDraftRevision(draftRow, 'other-rev')).toBe(true)
      expect(isDraftRevision({ ...draftRow, currentDraft: false }, 'rev-draft-1')).toBe(true)
      expect(isDraftRevision({ ...draftRow, currentDraft: false }, 'other-rev')).toBe(false)
    })

    it('prohibits rollback on current draft (契约 5)', () => {
      const draftRow: RevisionSummary = {
        revisionId: 'rev-draft-1',
        revisionNumber: 3,
        currentDraft: true,
        published: false,
      }
      // 不得允许以任意当前草稿 revisionId 制造“历史回退”
      expect(canRollbackRevision(draftRow, 'rev-draft-1')).toBe(false)
      expect(canRollbackRevision(draftRow, null)).toBe(false)
      // Even if currentDraft is false, if revisionId matches current draft, cannot rollback
      expect(canRollbackRevision({ ...draftRow, currentDraft: false }, 'rev-draft-1')).toBe(false)
    })

    it('allows rollback on immutable historical snapshots and online published snapshots (契约 5)', () => {
      const historyRow: RevisionSummary = {
        revisionId: 'rev-hist-1',
        revisionNumber: 1,
        currentDraft: false,
        published: false,
      }
      const onlineRow: RevisionSummary = {
        revisionId: 'rev-online-2',
        revisionNumber: 2,
        currentDraft: false,
        published: true,
      }

      expect(canRollbackRevision(historyRow, 'rev-draft-3')).toBe(true)
      expect(canRollbackRevision(onlineRow, 'rev-draft-3')).toBe(true)
    })

    it('disallows rollback when revisionId is empty or whitespace', () => {
      const invalidRow: RevisionSummary = {
        revisionId: '   ',
        currentDraft: false,
        published: false,
      }
      expect(canRollbackRevision(invalidRow, 'rev-draft-3')).toBe(false)
    })
  })

  describe('classifyRevisionRow (契约 4 & 9)', () => {
    it('classifies current unreleased draft as draft only, never as history snapshot', () => {
      const row: RevisionSummary = {
        revisionId: 'rev-draft-3',
        revisionNumber: 3,
        currentDraft: true,
        published: false,
      }
      const meta = classifyRevisionRow(row, 'rev-draft-3')
      expect(meta.isCurrentDraft).toBe(true)
      expect(meta.isPublished).toBe(false)
      expect(meta.isHistorySnapshot).toBe(false)
      expect(meta.canRollback).toBe(false)
      expect(meta.tags.map(t => t.type)).toEqual(['draft'])
    })

    it('classifies published draft (same revisionId) as online + current draft, not history snapshot', () => {
      const row: RevisionSummary = {
        revisionId: 'rev-pub-1',
        revisionNumber: 1,
        currentDraft: true,
        published: true,
      }
      const meta = classifyRevisionRow(row, 'rev-pub-1')
      expect(meta.isCurrentDraft).toBe(true)
      expect(meta.isPublished).toBe(true)
      expect(meta.isHistorySnapshot).toBe(false)
      expect(meta.canRollback).toBe(false)
      expect(meta.tags.map(t => t.type)).toEqual(['published', 'draft'])
    })

    it('classifies diverged online snapshot as published and rollable, not current draft', () => {
      const row: RevisionSummary = {
        revisionId: 'rev-pub-1',
        revisionNumber: 1,
        currentDraft: false,
        published: true,
      }
      const meta = classifyRevisionRow(row, 'rev-draft-2')
      expect(meta.isCurrentDraft).toBe(false)
      expect(meta.isPublished).toBe(true)
      expect(meta.isHistorySnapshot).toBe(false)
      expect(meta.canRollback).toBe(true)
      expect(meta.tags.map(t => t.type)).toEqual(['published'])
    })

    it('classifies legacy or older snapshots as history snapshot and rollable', () => {
      const row: RevisionSummary = {
        revisionId: 'rev-legacy-1',
        revisionNumber: 1,
        currentDraft: false,
        published: false,
      }
      const meta = classifyRevisionRow(row, 'rev-draft-3')
      expect(meta.isCurrentDraft).toBe(false)
      expect(meta.isPublished).toBe(false)
      expect(meta.isHistorySnapshot).toBe(true)
      expect(meta.canRollback).toBe(true)
      expect(meta.tags.map(t => t.type)).toEqual(['history'])
    })
  })

  describe('reconcileAuthoritativeRevisions (契约 4 & 8)', () => {
    it('relies strictly on authoritative server rows and does not fabricate historical snapshots', () => {
      const serverRows: RevisionSummary[] = [
        { revisionId: 'rev-online-1', revisionNumber: 1, published: true, currentDraft: false },
        { revisionId: 'rev-draft-2', revisionNumber: 2, published: false, currentDraft: true },
      ]
      const reconciled = reconcileAuthoritativeRevisions(serverRows)
      expect(reconciled).toHaveLength(2)
      expect(reconciled[0].revisionId).toBe('rev-online-1')
      expect(reconciled[1].revisionId).toBe('rev-draft-2')
      expect(reconciled[1].currentDraft).toBe(true)
    })

    it('deduplicates by revisionId preserving earliest appearance', () => {
      const rowsWithDuplicates: RevisionSummary[] = [
        { revisionId: 'rev-1', revisionNumber: 1, published: true, currentDraft: false },
        { revisionId: 'rev-1', revisionNumber: 1, published: true, currentDraft: true },
      ]
      const deduplicated = reconcileAuthoritativeRevisions(rowsWithDuplicates)
      expect(deduplicated).toHaveLength(1)
      expect(deduplicated[0].revisionId).toBe('rev-1')
    })
  })

  describe('Confirm Dialog Helpers', () => {
    it('detects danger action for rollback confirmation prompt', () => {
      expect(isDangerConfirmMessage(ROLLBACK_CONFIRM_PROMPT)).toBe(true)
      expect(isDangerConfirmMessage('确定删除此接口？')).toBe(true)
      expect(isDangerConfirmMessage('有未保存修改，确定离开？')).toBe(true)
      expect(isDangerConfirmMessage('普通操作确认')).toBe(false)
      expect(isDangerConfirmMessage('是否开始测试？')).toBe(false)
    })

    it('returns "确认回退" for rollback messages', () => {
      expect(confirmButtonText(ROLLBACK_CONFIRM_PROMPT)).toBe('确认回退')
      expect(confirmButtonText('确认回退到该版本？')).toBe('确认回退')
      expect(confirmButtonText('确认删除？')).toBe('确认删除')
      expect(confirmButtonText('离开页面？')).toBe('确认离开')
      expect(confirmButtonText('是否开始测试？')).toBe('开始测试')
      expect(confirmButtonText('保存操作')).toBe('确认执行')
    })
  })

  describe('trialCandidates & defaultSelectedRevision', () => {
    it('filters out unreleased draft while retaining published snapshot and history snapshots', () => {
      const rows: RevisionSummary[] = [
        { revisionId: 'rev-draft', revisionNumber: 3, published: false, currentDraft: true },
        { revisionId: 'rev-online', revisionNumber: 2, published: true, currentDraft: false },
        { revisionId: 'rev-legacy', revisionNumber: 1, published: false, currentDraft: false },
      ]
      const candidates = trialCandidates(rows, 'rev-draft')
      expect(candidates).toHaveLength(2)
      expect(candidates.map((c) => c.revisionId)).toEqual(['rev-online', 'rev-legacy'])
    })

    it('keeps published snapshot even if it currently matches draft revisionId', () => {
      const rows: RevisionSummary[] = [
        { revisionId: 'rev-same', revisionNumber: 1, published: true, currentDraft: true },
      ]
      const candidates = trialCandidates(rows, 'rev-same')
      expect(candidates).toHaveLength(1)
      expect(candidates[0].revisionId).toBe('rev-same')
    })

    it('defaults to online published version when present', () => {
      const candidates: RevisionSummary[] = [
        { revisionId: 'rev-hist-2', revisionNumber: 2, published: false, currentDraft: false },
        { revisionId: 'rev-online-1', revisionNumber: 1, published: true, currentDraft: false },
      ]
      const def = defaultSelectedRevision(candidates)
      expect(def?.revisionId).toBe('rev-online-1')
    })

    it('defaults to first historical snapshot when no online version is present', () => {
      const candidates: RevisionSummary[] = [
        { revisionId: 'rev-hist-2', revisionNumber: 2, published: false, currentDraft: false },
        { revisionId: 'rev-hist-1', revisionNumber: 1, published: false, currentDraft: false },
      ]
      const def = defaultSelectedRevision(candidates)
      expect(def?.revisionId).toBe('rev-hist-2')
    })

    it('returns null when candidates list is empty', () => {
      expect(defaultSelectedRevision([])).toBeNull()
    })
  })

  describe('formatRevisionTime', () => {
    it('formats ISO time to MM-DD HH:mm without faking date', () => {
      const formatted = formatRevisionTime('2026-10-14T20:30:00Z')
      expect(formatted).toMatch(/\d{2}-\d{2} \d{2}:\d{2}/)
    })

    it('returns "—" for missing, empty, or whitespace timestamps', () => {
      expect(formatRevisionTime()).toBe('—')
      expect(formatRevisionTime(null)).toBe('—')
      expect(formatRevisionTime('')).toBe('—')
      expect(formatRevisionTime('   ')).toBe('—')
      expect(formatRevisionTime('internal Config[responseTemplate=private]')).toBe('—')
    })
  })
})
