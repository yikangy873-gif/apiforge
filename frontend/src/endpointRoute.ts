import type { EndpointTransport } from './types'

export type PathMode = 'prefixed' | 'custom'
export type { EndpointTransport }

export interface RouteConfig {
  pathMode?: PathMode
  path: string
  successHttpStatus?: number
  transport?: EndpointTransport
}

export interface RouteView extends RouteConfig {
  requestPath?: string
}

export const DEFAULT_PATH_MODE: PathMode = 'prefixed'
export const DEFAULT_SUCCESS_HTTP_STATUS = 200
export const COMMON_SUCCESS_HTTP_STATUSES = [200, 201, 202]
export const DEFAULT_TRANSPORT: EndpointTransport = 'https'
export const VALID_TRANSPORTS: readonly EndpointTransport[] = ['https', 'http', 'both']

export const RESERVED_CUSTOM_PATH_PREFIXES: readonly string[] = [
  '/api/apps',
  '/api/datasources',
  '/api/sql',
  '/api/admin',
  '/error',
  '/actuator',
  '/apps',
  '/datasources',
  '/call-logs',
  '/sql-specification',
  '/model-services',
  '/models',
  '/admin',
  '/assets',
  '/src',
  '/node_modules',
  '/@vite',
  '/@id',
  '/@fs',
  '/@react-refresh',
  '/__vite',
  '/__open-in-editor',
  '/index.html',
  '/favicon.ico',
]

export const EXACT_RESERVED_PATHS: readonly string[] = [
  '/',
  '/api',
  '/api/open',
]

/**
 * 校验成功 HTTP 状态码必须是 200–299 的整数，排除 204、205。
 */
export function validSuccessHttpStatus(value: unknown): boolean {
  return typeof value === 'number' && Number.isInteger(value) && value >= 200 && value <= 299 && value !== 204 && value !== 205
}

/**
 * 校验发布协议必须是 https、http 或 both。
 */
export function isValidTransport(value: unknown): value is EndpointTransport {
  return value === 'https' || value === 'http' || value === 'both'
}

/**
 * 规范化发布协议：缺省或非有效值兜底为 https。
 */
export function validTransport(value: unknown): EndpointTransport {
  return value === 'http' || value === 'both' ? value : 'https'
}

/**
 * 返回发布协议错误提示；缺省 undefined 或 null 时返回 null（由默认 https 兜底）。
 */
export function transportError(value: unknown): string | null {
  if (value === undefined || value === null) return null
  if (!isValidTransport(value)) {
    return '发布协议只能是 https、http 或 both'
  }
  return null
}

/**
 * 返回成功 HTTP 状态码错误提示；缺省 undefined 时返回 null（由默认 200 兜底）。
 * 输入 204/205 时明确提示不支持以保留响应报文。
 */
export function successHttpStatusError(value: unknown): string | null {
  if (value === undefined) return null
  if (value === 204 || value === 205) {
    return '不支持204/205，请选择其他2xx状态码以保留响应报文'
  }
  if (!validSuccessHttpStatus(value)) {
    return '成功 HTTP 状态码须为 200–299 的整数（排除 204、205）'
  }
  return null
}

/**
 * 派生生效请求路径：
 * - custom: 原样返回 config.path
 * - prefixed / 缺省: 返回 /api/open/{appCode}{path}
 */
export function effectiveRequestPath(
  appCode: string,
  config: { pathMode?: PathMode; path: string; requestPath?: string },
): string {
  if ((config.pathMode ?? DEFAULT_PATH_MODE) === 'custom') {
    return config.path
  }
  const code = appCode.trim().replace(/^\/+|\/+$/g, '')
  const suffix = config.path.trim()
  return `/api/open/${code}${suffix.startsWith('/') ? suffix : '/' + suffix}`
}

export const requestPath = effectiveRequestPath

/**
 * 判断路径是否属于系统保留路径或其子路径。
 * 必须按整段匹配，不能将 /apps-extra/query 误当成 /apps/**。
 */
export function isReservedRoute(path: string): boolean {
  const normalized = (path || '').trim()
  if (EXACT_RESERVED_PATHS.includes(normalized)) {
    return true
  }
  for (const prefix of RESERVED_CUSTOM_PATH_PREFIXES) {
    if (normalized === prefix || normalized.startsWith(prefix + '/')) {
      return true
    }
  }
  return false
}

/**
 * 校验自定义完整路径：
 * - 以 / 开头的站点内固定路径，长度 2–256；
 * - ASCII 段只允许字母、数字、_、-、.、~；
 * - 拒绝绝对 URL、查询串、fragment、空白、% 编码、反斜杠、通配符、路径参数、重复斜杠、末尾斜杠、. / .. 整段；
 * - 拒绝系统保留路径及其子路径。
 */
export function customRequestPathError(path: string): string | null {
  if (typeof path !== 'string' || !path.startsWith('/')) {
    return '自定义路径须以 / 开头'
  }
  if (path.length < 2 || path.length > 256) {
    return '自定义路径长度须在 2–256 个字符之间'
  }
  if (path.includes('://')) {
    return '自定义路径不能包含协议或主机名'
  }
  if (path.includes('?') || path.includes('#')) {
    return '自定义路径不能包含查询参数或锚点'
  }
  if (/\s/.test(path)) {
    return '自定义路径不能包含空白字符'
  }
  if (path.includes('%')) {
    return '自定义路径不能包含 % 编码'
  }
  if (path.includes('\\')) {
    return '自定义路径不能包含反斜杠'
  }
  if (/[*+{}<>]/.test(path) || /:[a-zA-Z]/.test(path)) {
    return '自定义路径不能包含通配符或路径参数'
  }
  if (path.includes('//')) {
    return '自定义路径不能包含重复斜杠'
  }
  if (path.endsWith('/')) {
    return '自定义路径不能以斜杠结尾'
  }

  const segments = path.slice(1).split('/')
  for (const seg of segments) {
    if (seg === '.' || seg === '..') {
      return '自定义路径不能包含 . 或 .. 段'
    }
    if (!/^[a-zA-Z0-9_.~-]+$/.test(seg)) {
      return '自定义路径段只允许字母、数字、_、-、.、~'
    }
  }

  if (isReservedRoute(path)) {
    return `自定义路径不能使用系统保留路径：${path}`
  }

  return null
}

/** Shared guard for saved configuration and unsaved test drafts. Never coerce invalid values. */
export function endpointRouteErrors(config: { pathMode?: unknown; path?: string; successHttpStatus?: unknown; transport?: unknown }): string[] {
  const errors: string[] = []
  if (config.pathMode !== undefined && config.pathMode !== 'prefixed' && config.pathMode !== 'custom') {
    errors.push('路径模式须为默认前缀或自定义完整路径')
  }
  if (config.pathMode === 'custom') {
    const error = customRequestPathError(config.path ?? '')
    if (error) errors.push(error)
  }
  const statusError = successHttpStatusError(config.successHttpStatus)
  if (statusError) errors.push(statusError)
  const tError = transportError(config.transport)
  if (tError) errors.push(tError)
  return errors
}

/**
 * Vite 开发服务器同源代理 bypass 判断：
 * 返回 true 表示由前端 Vite 内部处理（SPA HTML / 静态资源 / HMR 等）；
 * 返回 false 表示由代理转发到后端 LINGYE_API_TARGET。
 */
export function shouldBypassProxy(urlOrPath: string): boolean {
  const pathname = (urlOrPath || '/').split('?')[0].split('#')[0]

  // 1. 根页面
  if (pathname === '/' || pathname === '') {
    return true
  }

  // 2. SPA 页面路由（按路径段匹配，不拦截 /apps-extra）
  if (pathname === '/apps' || pathname.startsWith('/apps/')) {
    return true
  }
  if (pathname === '/datasources' || pathname.startsWith('/datasources/')) {
    return true
  }
  if (pathname === '/call-logs' || pathname.startsWith('/call-logs/')) {
    return true
  }
  if (pathname === '/sql-specification' || pathname.startsWith('/sql-specification/')) {
    return true
  }
  if (pathname === '/model-services' || pathname.startsWith('/model-services/')) {
    return true
  }
  if (pathname === '/models' || pathname.startsWith('/models/')) {
    return true
  }
  if (pathname === '/cache-management' || pathname.startsWith('/cache-management/')) {
    return true
  }

  // 3. Vite 内部路径
  if (['/@vite', '/@id', '/@fs', '/@react-refresh', '/__vite', '/__open-in-editor'].some(prefix => pathname === prefix || pathname.startsWith(prefix + '/'))) {
    return true
  }

  // 4. 前端源码与依赖
  if (['/src', '/node_modules', '/assets'].some(prefix => pathname === prefix || pathname.startsWith(prefix + '/'))) {
    return true
  }

  // 5. 常见静态页面与资源文件
  if (pathname === '/index.html' || pathname === '/favicon.ico') {
    return true
  }
  // 其余均为待转发给后端的接口路径（含 /api/** 及 /staff/query 等自定义路径）
  return false
}
