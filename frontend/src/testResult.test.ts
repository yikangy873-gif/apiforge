import { describe, expect, it } from 'vitest'
import {
  shouldShowTestFailureBanner,
  shouldShowTestRollbackHint,
  transactionStatusLabel,
} from './testResult'

describe('测试结果失败红条', () => {
  it('passed + rolledBack 不显示失败红条（测试常态回滚）', () => {
    expect(
      shouldShowTestFailureBanner({
        outcome: 'passed',
        statements: [{ index: 1, status: 'success', affectedRows: 1, returnedFields: ['staff_name'] }],
      }),
    ).toBe(false)
    expect(
      shouldShowTestRollbackHint({
        outcome: 'passed',
        rolledBack: true,
      }),
    ).toBe(true)
  })

  it('有 failed 语句时显示失败红条', () => {
    expect(
      shouldShowTestFailureBanner({
        outcome: 'failed',
        statements: [
          { index: 1, status: 'failed', affectedRows: null, returnedFields: [] },
        ],
      }),
    ).toBe(true)
    expect(
      shouldShowTestFailureBanner({
        outcome: 'passed',
        statements: [
          { index: 1, status: 'failed', affectedRows: null, returnedFields: [] },
        ],
      }),
    ).toBe(true)
  })

  it('outcome 非 passed 时显示失败红条', () => {
    expect(
      shouldShowTestFailureBanner({
        outcome: 'failed',
        statements: [{ index: 1, status: 'success', affectedRows: 0, returnedFields: [] }],
      }),
    ).toBe(true)
    expect(
      shouldShowTestFailureBanner({
        outcome: 'unknown',
        statements: [],
      }),
    ).toBe(true)
  })

  it('passed 且未回滚时不显示回滚提示', () => {
    expect(
      shouldShowTestRollbackHint({
        outcome: 'passed',
        rolledBack: false,
      }),
    ).toBe(false)
    expect(
      shouldShowTestRollbackHint({
        outcome: 'failed',
        rolledBack: true,
      }),
    ).toBe(false)
  })
})

describe('事务状态文案转换', () => {
  it('正确将后端事务状态代码转为中文标签', () => {
    expect(transactionStatusLabel('rolled_back')).toBe('已回滚')
    expect(transactionStatusLabel('committed')).toBe('已提交')
    expect(transactionStatusLabel('active')).toBe('执行中')
    expect(transactionStatusLabel(undefined)).toBe('未知')
    expect(transactionStatusLabel('custom')).toBe('custom')
  })
})
