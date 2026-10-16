/**
 * 本机免登录管理接口访问边界与安全防护
 *
 * 严格保护 /admin/v1 及所有 /admin 路径，防止局域网（LAN）或外部未经授权访问。
 * 检查条件：
 * 1. req.socket.remoteAddress 必须为 loopback（绝不信任 X-Forwarded-For）
 * 2. Host 头必须为本机合法 host（localhost / 127.0.0.1 / [::1]）
 * 3. Origin（若存在）必须为本机同源
 * 4. URL 规范化与防变形绕过（支持百分号编码还原、连续斜杠与相对路径解析）
 */

export interface AdminRequestLike {
  url?: string | null
  protocol?: string | null
  socket?: { remoteAddress?: string | null; encrypted?: boolean } | null
  headers?: Record<string, string | string[] | undefined> | null
}

export interface AdminCheckResult {
  allowed: boolean
  status?: number
  reason?: string
}

/**
 * 校验 IP 是否为 loopback 环回地址。
 * 涵盖 IPv4 127.0.0.0/8、IPv6 ::1 以及 IPv4-mapped IPv6 ::ffff:127.x.x.x。
 */
export function isLoopbackAddress(remoteAddress?: string | null): boolean {
  if (!remoteAddress || typeof remoteAddress !== 'string') return false
  const addr = remoteAddress.trim().toLowerCase().split('%')[0] // 剥除 scope id 如 %lo0

  // 1. IPv4 loopback: 127.0.0.0/8
  if (/^127(?:\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$/.test(addr)) {
    return true
  }

  // 2. IPv6 loopback: ::1
  if (addr === '::1' || addr === '0:0:0:0:0:0:0:1') {
    return true
  }

  // 3. IPv4-mapped IPv6: ::ffff:127.x.x.x
  if (addr.startsWith('::ffff:')) {
    const ipv4 = addr.slice(7)
    return isLoopbackAddress(ipv4)
  }

  return false
}

/**
 * 校验 Host 头部是否为预期本机 Host。
 */
export function isValidLocalHost(host?: string | null): boolean {
  if (!host || typeof host !== 'string') return false
  const rawHost = host.trim().toLowerCase()
  if (!rawHost) return false

  // 移除端口号
  let hostname = rawHost
  if (rawHost.startsWith('[')) {
    // IPv6: [::1]:5173
    const closeBracket = rawHost.indexOf(']')
    if (closeBracket !== -1) {
      hostname = rawHost.slice(0, closeBracket + 1)
    }
  } else {
    hostname = rawHost.split(':')[0]
  }

  if (hostname === 'localhost' || hostname === '127.0.0.1' || hostname === '[::1]' || isLoopbackAddress(hostname)) {
    return true
  }

  return false
}

/**
 * 提取指定名称的全部头部值，检测重复 Header
 */
export function getHeaderValues(
  headers: Record<string, string | string[] | undefined> | null | undefined,
  name: string
): string[] {
  if (!headers) return []
  const target = name.toLowerCase()
  const list: string[] = []
  for (const [k, v] of Object.entries(headers)) {
    if (k.toLowerCase() === target && v !== undefined && v !== null) {
      if (Array.isArray(v)) {
        for (const item of v) {
          list.push(item)
        }
      } else {
        list.push(v)
      }
    }
  }
  return list
}

/**
 * 解析 Host 头部，得到规范化 hostname 与有效端口
 */
export function parseHostHeader(
  host: string,
  defaultPort: string
): { hostname: string; port: string } | null {
  const trimmed = host.trim().toLowerCase()
  if (!trimmed || trimmed.includes(',')) return null

  if (trimmed.startsWith('[')) {
    const close = trimmed.indexOf(']')
    if (close === -1) return null
    const hostname = trimmed.slice(1, close) // '::1'
    const rest = trimmed.slice(close + 1)
    let port = defaultPort
    if (rest.startsWith(':')) {
      port = rest.slice(1)
      if (!/^\d+$/.test(port)) return null
    } else if (rest) {
      return null
    }
    return { hostname, port }
  }

  const parts = trimmed.split(':')
  if (parts.length === 1) {
    return { hostname: parts[0], port: defaultPort }
  }
  if (parts.length === 2) {
    const [hostname, port] = parts
    if (!/^\d+$/.test(port)) return null
    return { hostname, port }
  }
  return null
}

/**
 * 校验 Origin 是否与实际 Host 属于真正同源：
 * - Origin absent 放行（普通非浏览器客户端支持）
 * - 多个 Host 或 Origin 头部直接拒绝
 * - 比较 protocol / hostname / 有效端口，任何不匹配一律拒绝
 */
export function isSameOriginAsHost(
  req: AdminRequestLike,
  host: string
): { sameOrigin: boolean; reason?: string } {
  const headers = req.headers || {}
  const originEntries = getHeaderValues(headers, 'origin')

  // 多个 Origin 头部（包括数组或逗号分隔）一律拒绝
  if (originEntries.length > 1) {
    return { sameOrigin: false, reason: '检测到多个 Origin 头部，存在跨源风险' }
  }
  if (originEntries.length === 1 && originEntries[0].includes(',')) {
    return { sameOrigin: false, reason: '检测到多个 Origin 头部值，存在跨源风险' }
  }

  // Origin absent 支持普通客户端（非浏览器）
  if (originEntries.length === 0 || !originEntries[0].trim()) {
    return { sameOrigin: true }
  }

  const rawOrigin = originEntries[0].trim()
  if (rawOrigin === 'null') {
    return { sameOrigin: false, reason: '禁止来自 null Origin 的请求' }
  }

  let originUrl: URL
  try {
    originUrl = new URL(rawOrigin)
  } catch {
    return { sameOrigin: false, reason: 'Origin 格式无效' }
  }

  if (originUrl.protocol !== 'http:' && originUrl.protocol !== 'https:') {
    return { sameOrigin: false, reason: 'Origin 协议不受支持' }
  }

  // 确定请求预期协议（默认 http）
  const expectedProto = (req.protocol || (req.socket?.encrypted ? 'https' : 'http'))
    .toLowerCase()
    .replace(/:$/, '')
  const originProto = originUrl.protocol.slice(0, -1) // 去除末尾冒号

  if (originProto !== expectedProto) {
    return { sameOrigin: false, reason: `Origin 协议 (${originProto}) 与请求协议 (${expectedProto}) 不一致` }
  }

  const defaultPort = expectedProto === 'https' ? '443' : '80'
  const parsedHost = parseHostHeader(host, defaultPort)
  if (!parsedHost) {
    return { sameOrigin: false, reason: 'Host 头部格式无效' }
  }

  let originHostname = originUrl.hostname.toLowerCase()
  if (originHostname.startsWith('[') && originHostname.endsWith(']')) {
    originHostname = originHostname.slice(1, -1)
  }

  const originPort = originUrl.port || defaultPort

  // 严格比对 hostname
  if (originHostname !== parsedHost.hostname) {
    return {
      sameOrigin: false,
      reason: `Origin 主机名 (${originHostname}) 与 Host (${parsedHost.hostname}) 不一致`,
    }
  }

  // 严格比对有效端口
  if (originPort !== parsedHost.port) {
    return {
      sameOrigin: false,
      reason: `Origin 端口 (${originPort}) 与 Host 端口 (${parsedHost.port}) 不一致`,
    }
  }

  return { sameOrigin: true }
}

/**
 * 兼容旧接口：校验 Origin 头部是否为本机同源（配合单一 Host 校验）
 */
export function isValidLocalOrigin(origin?: string | null, host = 'localhost'): boolean {
  return isSameOriginAsHost({ headers: origin ? { origin } : {} }, host).sameOrigin
}

/**
 * 安全规范化请求路径：
 * - 剥除 query 与 hash
 * - 递归/安全解码 URI 百分号编码
 * - 压缩重复斜杠
 * - 解析 . 与 .. 段
 */
export function normalizeRequestPath(url?: string | null): string {
  if (!url || typeof url !== 'string') return '/'
  const rawPath = url.split('?')[0].split('#')[0]

  let decoded = rawPath
  try {
    decoded = decodeURIComponent(rawPath)
  } catch {
    // 遇到非法编码时尽力分段解码
    decoded = rawPath.replace(/%([0-9a-fA-F]{2})/g, (_, hex) => {
      try {
        return String.fromCharCode(parseInt(hex, 16))
      } catch {
        return ''
      }
    })
  }

  // 规范化斜杠与段
  const segments = decoded.split('/').filter(Boolean)
  const resolved: string[] = []
  for (const seg of segments) {
    if (seg === '.') continue
    if (seg === '..') {
      resolved.pop()
    } else {
      resolved.push(seg)
    }
  }

  return '/' + resolved.join('/')
}

/**
 * 判断请求路径是否指向管理接口（/admin 或 /admin/**）。
 */
export function isAdminPath(url?: string | null): boolean {
  const normalized = normalizeRequestPath(url)
  return normalized === '/admin' || normalized.startsWith('/admin/')
}

/**
 * 核心访问边界检查函数：
 * 对所有访问管理接口的请求校验 loopback、Host 与 Origin 真同源。
 */
export function checkAdminAccess(req: AdminRequestLike): AdminCheckResult {
  if (!isAdminPath(req.url)) {
    return { allowed: true }
  }

  // 1. 严格从 socket.remoteAddress 取真实连接 IP，不采用 X-Forwarded-For
  const remoteAddress = req.socket?.remoteAddress
  if (!isLoopbackAddress(remoteAddress)) {
    return {
      allowed: false,
      status: 403,
      reason: '管理接口仅限本机访问 (Remote address is not loopback)',
    }
  }

  // 2. 检查 Host 头部，拒绝多个 Host 头部
  const headers = req.headers || {}
  const hostEntries = getHeaderValues(headers, 'host')
  if (hostEntries.length !== 1 || hostEntries[0].includes(',')) {
    return {
      allowed: false,
      status: 403,
      reason: '管理接口必须且仅允许单一有效 Host 头部',
    }
  }

  const host = hostEntries[0]
  if (!isValidLocalHost(host)) {
    return {
      allowed: false,
      status: 403,
      reason: '管理接口仅限本机访问 (Host header is not local)',
    }
  }

  // 3. 真同源校验：比较实际 Host 与 Origin 的协议、hostname、有效端口，拒绝不同端口/协议/多头
  const sameOriginCheck = isSameOriginAsHost(req, host)
  if (!sameOriginCheck.sameOrigin) {
    return {
      allowed: false,
      status: 403,
      reason: `管理接口仅限本机同源访问 (${sameOriginCheck.reason})`,
    }
  }

  return { allowed: true }
}

/**
 * Connect/Vite 中间件：
 * 拦截所有针对 /admin/* 的局域网或外部请求并直接返回 403。
 */
export function createAdminGuardMiddleware() {
  return (req: any, res: any, next: () => void) => {
    const check = checkAdminAccess({
      url: req.url,
      socket: req.socket,
      headers: req.headers,
    })

    if (!check.allowed) {
      res.statusCode = check.status || 403
      res.setHeader('Content-Type', 'application/json; charset=utf-8')
      res.end(
        JSON.stringify({
          code: 'FORBIDDEN',
          message: check.reason || '管理接口仅限本机访问',
          requestId: '',
        })
      )
      return
    }

    next()
  }
}
