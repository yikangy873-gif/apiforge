import type { ParamRow, HttpMethod } from '../types'

/**
 * 规整请求取值路径：空值、空白、null 归一为 null（代表按 SQL 参数名取顶层）。
 */
export function normalizeRequestPath(path?: string | null): string | null {
  if (path === null || path === undefined) return null
  if (typeof path !== 'string') return null
  const trimmed = path.trim()
  return trimmed.length > 0 ? trimmed : null
}

const SEGMENT_PATTERN = /^[A-Za-z_][A-Za-z0-9_]{0,62}$/

/**
 * 校验请求取值路径语法及契约规则：
 * - null / 未配置：合法（按 name 取顶层）
 * - 非字符串：报错
 * - GET 请求：任何非空路径报错
 * - 非空路径：trim 后点分键，每段 [A-Za-z_][A-Za-z0-9_]{0,62}，最多 32 段，总长 <= 1024
 * - 不支持 $、[]、通配符、空段等
 */
export function validateRequestPath(path?: string | null, method: HttpMethod = 'POST'): string | null {
  if (path === null || path === undefined) return null
  if (typeof path !== 'string') {
    return '请求取值路径须为字符串'
  }
  const trimmed = path.trim()
  if (!trimmed) return null

  if (method === 'GET') {
    return 'GET 请求不支持嵌套路径，仅支持顶层查询参数'
  }

  if (trimmed.length > 1024) {
    return '请求路径总长度不能超过 1024 字符'
  }

  if (trimmed.startsWith('.') || trimmed.endsWith('.') || trimmed.includes('..')) {
    return '路径格式无效：段名不能为空（如 data..state 或以点开头/结尾）'
  }

  if (/[\$\[\]\*\?\(\)\#\@\!\^\&\+\=\{\}\<\>\/\\|\'\"\`]/.test(trimmed)) {
    return '路径仅支持字母、数字、下划线及点分层级，不支持 $、[]、通配符等语法'
  }

  const segments = trimmed.split('.')
  if (segments.length > 32) {
    return '路径层级不能超过 32 层'
  }

  for (const seg of segments) {
    if (!SEGMENT_PATTERN.test(seg)) {
      return `路径段 "${seg}" 无效：须以字母或下划线开头，仅含字母、数字、下划线，最多 63 字符`
    }
  }

  return null
}

/**
 * 分割路径为对象键数组。若路径未配置，则回退为 [fallbackName]。
 */
export function splitPath(path?: string | null, fallbackName: string = ''): string[] {
  const norm = normalizeRequestPath(path)
  if (norm) {
    return norm.split('.')
  }
  return fallbackName ? [fallbackName] : []
}

export interface PathLookupResult {
  present: boolean
  value?: unknown
  structureError?: string
}

/**
 * 按路径只读自身键提取字段值。
 * 遵循冻结算法：
 * - 路径未结束时遇到 null、数组或标量，报请求结构错误
 * - 对象缺失任一键，返回 present = false
 * - 仅访问自身键，不遍历原型链
 */
export function readPathValue(
  payload: unknown,
  path: string | null | undefined,
  fallbackName: string,
): PathLookupResult {
  if (payload === null || typeof payload !== 'object' || Array.isArray(payload)) {
    return { present: false, structureError: '根请求体须为非空 JSON 对象' }
  }

  const segments = splitPath(path, fallbackName)
  if (!segments.length) return { present: false }

  let cursor: any = payload
  for (let i = 0; i < segments.length; i++) {
    const key = segments[i]
    const isLeaf = i === segments.length - 1

    if (cursor === null || typeof cursor !== 'object' || Array.isArray(cursor)) {
      const parentPath = segments.slice(0, i).join('.')
      return {
        present: false,
        structureError: `父节点 "${parentPath}" 不是对象（当前为 ${cursor === null ? 'null' : Array.isArray(cursor) ? '数组' : typeof cursor}）`,
      }
    }

    if (!Object.prototype.hasOwnProperty.call(cursor, key)) {
      return { present: false }
    }

    cursor = cursor[key]

    if (!isLeaf) {
      if (cursor === null || typeof cursor !== 'object' || Array.isArray(cursor)) {
        const nodePath = segments.slice(0, i + 1).join('.')
        return {
          present: false,
          structureError: `节点 "${nodePath}" 不是对象（当前为 ${cursor === null ? 'null' : Array.isArray(cursor) ? '数组' : typeof cursor}）`,
        }
      }
    }
  }

  return { present: true, value: cursor }
}

/**
 * 安全设置路径值，防止原型污染并保留兄弟字段。
 * 父节点冲突时返回错误，不静默覆盖。
 */
export function setPathValue(
  payload: Record<string, unknown>,
  path: string | null | undefined,
  fallbackName: string,
  value: unknown,
): { ok: boolean; error?: string } {
  const segments = splitPath(path, fallbackName)
  if (!segments.length) return { ok: false, error: '缺少有效参数名或路径' }

  let cursor: Record<string, unknown> = payload
  for (let i = 0; i < segments.length - 1; i++) {
    const key = segments[i]
    if (Object.prototype.hasOwnProperty.call(cursor, key)) {
      const next = cursor[key]
      if (next === null || typeof next !== 'object' || Array.isArray(next)) {
        const parentPath = segments.slice(0, i + 1).join('.')
        return {
          ok: false,
          error: `父节点 "${parentPath}" 不是对象（当前为 ${next === null ? 'null' : Array.isArray(next) ? '数组' : typeof next}），无法写入`,
        }
      }
      cursor = next as Record<string, unknown>
    } else {
      const child = Object.create(null)
      Object.defineProperty(cursor, key, {
        value: child,
        enumerable: true,
        writable: true,
        configurable: true,
      })
      cursor = child
    }
  }

  const leafKey = segments[segments.length - 1]
  Object.defineProperty(cursor, leafKey, {
    value,
    enumerable: true,
    writable: true,
    configurable: true,
  })

  return { ok: true }
}

/**
 * 省略指定路径的叶子字段，保留父节点及其兄弟字段。
 */
export function deletePathValue(
  payload: Record<string, unknown>,
  path: string | null | undefined,
  fallbackName: string,
): { ok: boolean; error?: string } {
  const segments = splitPath(path, fallbackName)
  if (!segments.length) return { ok: false }

  let cursor: Record<string, unknown> = payload
  for (let i = 0; i < segments.length - 1; i++) {
    const key = segments[i]
    if (!Object.prototype.hasOwnProperty.call(cursor, key)) {
      return { ok: true } // 已经不存在
    }
    const next = cursor[key]
    if (next === null || typeof next !== 'object' || Array.isArray(next)) {
      return {
        ok: false,
        error: `父节点 "${segments.slice(0, i + 1).join('.')}" 不是对象`,
      }
    }
    cursor = next as Record<string, unknown>
  }

  const leafKey = segments[segments.length - 1]
  if (Object.prototype.hasOwnProperty.call(cursor, leafKey)) {
    delete cursor[leafKey]
  }
  return { ok: true }
}

/**
 * 基于参数定义构建嵌套测试/示例 Payload，冲突时不破坏结构并记录冲突警告。
 */
export function buildExamplePayload(
  params: ParamRow[],
  existingPayload: Record<string, unknown> = {},
): { payload: Record<string, unknown>; conflicts: string[] } {
  // 深拷贝已有数据
  const result: Record<string, unknown> = JSON.parse(JSON.stringify(existingPayload || {}))
  const conflicts: string[] = []

  for (const param of params) {
    if (param.exampleValue === undefined) continue
    if (param.exampleValue === null && !(param.nullable ?? !param.required)) continue

    const lookup = readPathValue(result, param.requestPath, param.name)
    if (lookup.present) {
      // 已经有值，保留已有数据
      continue
    }

    const setRes = setPathValue(
      result,
      param.requestPath,
      param.name,
      JSON.parse(JSON.stringify(param.exampleValue)),
    )
    if (!setRes.ok && setRes.error) {
      conflicts.push(`参数 ${param.name} 写入示例值失败：${setRes.error}`)
    }
  }

  return { payload: result, conflicts }
}

export interface NestedCandidate {
  name: string
  requestPath: string | null
  value: unknown
}

/**
 * 递归展开对象结构为候选路径映射，数组保持整体，不展开索引。
 */
export function extractNestedParamCandidates(
  value: unknown,
  prefix = '',
): NestedCandidate[] {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) {
    return []
  }

  const candidates: NestedCandidate[] = []
  for (const [key, field] of Object.entries(value as Record<string, unknown>)) {
    const currentPath = prefix ? `${prefix}.${key}` : key
    if (field !== null && typeof field === 'object' && !Array.isArray(field)) {
      // 如果子对象是空对象 {}，作为 jsonb 候选
      if (Object.keys(field).length === 0) {
        candidates.push({
          name: key,
          requestPath: prefix ? currentPath : null,
          value: field,
        })
      } else {
        // 递归展开
        candidates.push(...extractNestedParamCandidates(field, currentPath))
      }
    } else {
      candidates.push({
        name: key,
        requestPath: prefix ? currentPath : null,
        value: field,
      })
    }
  }

  return candidates
}

/**
 * 校验在表单模式下对 param 进行写入或省略时，是否会与配置的其他参数路径发生破坏性覆盖冲突。
 * 如果存在冲突，返回错误描述文本；否则返回 null。
 */
export function validateFormPathWrite(
  targetParam: ParamRow,
  isOmit: boolean,
  targetValue: unknown,
  currentPayload: Record<string, unknown>,
  allParams: ParamRow[],
): string | null {
  const targetPath = (targetParam.requestPath || targetParam.name).trim()

  for (const other of allParams) {
    if (other === targetParam || other.name === targetParam.name) continue
    const otherPath = (other.requestPath || other.name).trim()
    if (!otherPath) continue

    // 检查 1: targetPath 是 otherPath 的祖先节点（例如 targetPath 为 "data"，otherPath 为 "data.state"）
    if (otherPath.startsWith(targetPath + '.')) {
      if (isOmit) {
        return `参数 "${targetParam.name}"（路径 ${targetPath}）与参数 "${other.name}"（路径 ${otherPath}）重叠：表单模式下省略父节点会静默删除子参数，操作已阻止。请在 JSON 模式编辑。`
      }
      if (targetValue === null) {
        return `参数 "${targetParam.name}"（路径 ${targetPath}）与参数 "${other.name}"（路径 ${otherPath}）重叠：表单模式下将父节点设为 null 会静默删除子参数，操作已阻止。请在 JSON 模式编辑。`
      }
      if (typeof targetValue !== 'object' || Array.isArray(targetValue)) {
        return `参数 "${targetParam.name}"（路径 ${targetPath}）与参数 "${other.name}"（路径 ${otherPath}）重叠：父节点必须为对象以保留子参数，操作已阻止。请在 JSON 模式编辑。`
      }
      // 如果 targetValue 是对象（例如用户把 data 改成了 {} 或 {"foo": 1}），
      // 检查子路径在 targetValue 中是否存在；如果不存在或被删除，阻止该写入
      const subPath = otherPath.slice(targetPath.length + 1)
      const lookup = readPathValue(targetValue as Record<string, unknown>, subPath, other.name)
      if (!lookup.present) {
        return `参数 "${targetParam.name}"（路径 ${targetPath}）与参数 "${other.name}"（路径 ${otherPath}）重叠：写入的值未包含子参数 "${other.name}"，表单模式下不可静默删除，操作已阻止。请在 JSON 模式编辑。`
      }
    }

    // 检查 2: targetPath 是 otherPath 的子节点（例如 targetPath 为 "data.state"，otherPath 为 "data"）
    if (targetPath.startsWith(otherPath + '.')) {
      const parentLookup = readPathValue(currentPayload, otherPath, other.name)
      if (
        parentLookup.present &&
        (parentLookup.value === null || typeof parentLookup.value !== 'object' || Array.isArray(parentLookup.value))
      ) {
        return `参数 "${targetParam.name}"（路径 ${targetPath}）无法写入：父级参数 "${other.name}" 当前不是对象。请在 JSON 模式修正。`
      }
    }
  }

  return null
}
