/**
 * 接口修订展示版本号（如 v1、v2）工具函数。
 * 遵循冻结契约：
 * 1. 字段解析只接受正安全整数，不强转字符串、不接收 NaN/小数/负数。
 * 2. 展示优先为 `v${revisionNumber}`，无版本时由传入的 empty（如“尚未保存 / 尚未测试 / 未发布”）决定。
 * 3. 旧响应有 UUID 没有编号则显示“版本号待同步”，不得把短 UUID 继续当版本号，也不得猜成 v1。
 * 4. 禁止使用 rowVersion、列表序号或 UUID 自行编号。
 */

export function validRevisionNumber(value: unknown): number | null {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0 ? value : null
}

export function revisionVersion(value: unknown, revisionId?: string | null, empty = '—'): string {
  const n = validRevisionNumber(value)
  return n !== null ? `v${n}` : revisionId?.trim() ? '版本号待同步' : empty
}
