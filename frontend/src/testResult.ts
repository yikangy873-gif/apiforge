import type { LimitExceeded, RealScriptTest, StatementRunStatus } from './types'

/** 把后端的超限字段译成界面上的那一项。没有字段就不显示超限。 */
export function limitExceededLabel(key: LimitExceeded | null | undefined): string | null {
  if (key === 'timeout') return '超时'
  if (key === 'maxReturnRows') return '返回条数'
  if (key === 'maxAffectedRows') return '影响行数'
  return null
}

export function statementStatusLabel(status: StatementRunStatus): string {
  if (status === 'success') return '成功'
  if (status === 'failed') return '失败'
  if (status === 'unknown') return '结果未知'
  return '未执行'
}

export function transactionStatusLabel(status: string | undefined): string {
  if (status === 'rolled_back') return '已回滚'
  if (status === 'committed') return '已提交'
  if (status === 'active') return '执行中'
  if (status === 'not_applicable') return '不适用（无 SQL）'
  return status || '未知'
}

type FailureBannerInput = Pick<RealScriptTest, 'outcome' | 'statements'>

/**
 * 测试结果失败红条：仅在有 failed 语句或 outcome 非 passed 时显示。
 * passed + rolledBack 是测试模式常态回滚，不算失败，不要红条。
 */
export function shouldShowTestFailureBanner(view: FailureBannerInput): boolean {
  if (view.outcome !== 'passed') return true
  return view.statements.some((row) => row.status === 'failed')
}

type RollbackHintInput = Pick<RealScriptTest, 'outcome' | 'rolledBack'>

/**
 * 测试已回滚中性提示：passed 且 rolledBack 时显示（绿条优先，本条非错误红条）。
 */
export function shouldShowTestRollbackHint(view: RollbackHintInput): boolean {
  return view.outcome === 'passed' && view.rolledBack
}
