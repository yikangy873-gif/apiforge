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

/**
 * 工作台顶栏当前草稿流水线步骤文案：
 * - 草稿保存不分配发布版本（revisionNumber: null）；
 * - 未保存显示“草稿”，已保存显示“已保存草稿”（或编辑中“草稿 (含未保存修改)”）；
 * - 已编号历史修订显示“vN”；
 * - 绝不显示“版本号待同步”或“尚未保存”，不预测“vN”。
 */
export function draftPipelineLabel(opts?: {
  revisionId?: string | null
  revisionNumber?: unknown
  dirty?: boolean
}): string {
  const n = validRevisionNumber(opts?.revisionNumber)
  if (n !== null) return `v${n}`
  if (opts?.revisionId && String(opts.revisionId).trim()) {
    return opts.dirty ? '草稿 (含未保存修改)' : '已保存草稿'
  }
  return '草稿'
}

/**
 * 工作台顶栏最近测试流水线步骤文案：
 * - 当前草稿测试通过（testedRevisionId === revisionId 且未分配发布版本）：显示“草稿已测试”；
 * - 已编号历史修订测试通过：显示“vN”；
 * - 未测试或已变更失效：显示 fallback（默认“尚未测试”）。
 */
export function draftTestedLabel(opts?: {
  revisionId?: string | null
  testedRevisionId?: string | null
  testedRevisionNumber?: unknown
  fallback?: string
}): string {
  const fallback = opts?.fallback ?? '尚未测试'
  if (opts?.testedRevisionId && opts?.revisionId && opts.testedRevisionId === opts.revisionId) {
    const n = validRevisionNumber(opts.testedRevisionNumber)
    return n !== null ? `v${n}` : '草稿已测试'
  }
  return fallback
}

/**
 * 历史回退为草稿后的提示文案：
 * - 恢复为草稿不分配发布版本，显示“已回退为新草稿，请测试后发布”；
 * - 绝不显示“版本号待同步”。
 */
export function draftRollbackNotice(opts?: {
  revisionNumber?: unknown
  rolledBackFromRevisionNumber?: unknown
}): string {
  const n = validRevisionNumber(opts?.revisionNumber)
  return n !== null ? `已回退为新草稿 v${n}，请测试后发布` : '已回退为新草稿，请测试后发布'
}

/**
 * 接口调用文档中的版本气泡：
 * - 发布模式：显示“发布快照 vN”或“发布快照 未发布”；
 * - 草稿模式：未编号保存草稿显示“已保存草稿”，含未保存修改显示“当前草稿 (含未保存修改)”，未保存显示“草稿”。
 */
export function draftDocPillLabel(opts: {
  docMode: 'published' | 'draft'
  docContract?: { revisionNumber?: unknown; revisionId?: string | null } | null
  dirty?: boolean
  endpointHasRevisionId?: boolean
}): string {
  if (opts.docMode === 'published') {
    return '发布快照 ' + revisionVersion(opts.docContract?.revisionNumber, opts.docContract?.revisionId, '未发布')
  }
  const n = validRevisionNumber(opts.docContract?.revisionNumber)
  if (n !== null) {
    return opts.dirty ? `当前草稿 v${n} (含未保存修改)` : `已保存草稿 v${n}`
  }
  if (opts.dirty) {
    return '当前草稿 (含未保存修改)'
  }
  return opts.endpointHasRevisionId ? '已保存草稿' : '草稿'
}

/**
 * 服务端草稿基线冲突提示文案：
 * - 若 fresh 端草稿未编号，不展示“（修订：版本号待同步）”或内部 UUID；
 * - 若有合法编号则展示“（修订：vN）”。
 */
export function draftBaselineConflictNotice(freshRevisionNumber: unknown): string {
  const n = validRevisionNumber(freshRevisionNumber)
  return n !== null
    ? `检测到服务端草稿已由其他操作更新（修订：v${n}）。本地输入已保留为未保存修改，请重新加载确认，禁止直接发布。`
    : '检测到服务端草稿已由其他操作更新。本地输入已保留为未保存修改，请重新加载确认，禁止直接发布。'
}
