import { describe, expect, it } from 'vitest'
import {
  isLoopbackAddress,
  isValidLocalHost,
  isValidLocalOrigin,
  normalizeRequestPath,
  isAdminPath,
  checkAdminAccess,
} from './adminProxyGuard'

describe('adminProxyGuard 访问边界与免登录代理保护', () => {
  describe('isLoopbackAddress', () => {
    it('正确识别各种 loopback 地址', () => {
      expect(isLoopbackAddress('127.0.0.1')).toBe(true)
      expect(isLoopbackAddress('127.0.0.2')).toBe(true)
      expect(isLoopbackAddress('127.1.2.3')).toBe(true)
      expect(isLoopbackAddress('::1')).toBe(true)
      expect(isLoopbackAddress('::ffff:127.0.0.1')).toBe(true)
      expect(isLoopbackAddress('::ffff:127.0.0.2')).toBe(true)
    })

    it('严格拒绝局域网与公网 IP', () => {
      expect(isLoopbackAddress('192.168.1.100')).toBe(false)
      expect(isLoopbackAddress('10.0.0.2')).toBe(false)
      expect(isLoopbackAddress('172.16.0.5')).toBe(false)
      expect(isLoopbackAddress('8.8.8.8')).toBe(false)
      expect(isLoopbackAddress('::ffff:192.168.1.100')).toBe(false)
      expect(isLoopbackAddress(undefined)).toBe(false)
      expect(isLoopbackAddress(null)).toBe(false)
      expect(isLoopbackAddress('')).toBe(false)
    })
  })

  describe('isValidLocalHost', () => {
    it('允许本机 localhost 与 loopback IP 的 Host', () => {
      expect(isValidLocalHost('localhost')).toBe(true)
      expect(isValidLocalHost('localhost:5173')).toBe(true)
      expect(isValidLocalHost('127.0.0.1')).toBe(true)
      expect(isValidLocalHost('127.0.0.1:5173')).toBe(true)
      expect(isValidLocalHost('[::1]')).toBe(true)
      expect(isValidLocalHost('[::1]:5173')).toBe(true)
    })

    it('拒绝来自局域网或外部域名的 Host', () => {
      expect(isValidLocalHost('192.168.1.100:5173')).toBe(false)
      expect(isValidLocalHost('10.0.0.5:5173')).toBe(false)
      expect(isValidLocalHost('example.com')).toBe(false)
      expect(isValidLocalHost('attacker.com:5173')).toBe(false)
      expect(isValidLocalHost('')).toBe(false)
      expect(isValidLocalHost(undefined)).toBe(false)
    })
  })

  describe('isSameOriginAsHost 与真同源校验', () => {
    it('当 Origin 缺省时放行（支持普通非浏览器客户端请求）', () => {
      expect(isValidLocalOrigin(undefined, 'localhost:5173')).toBe(true)
      expect(isValidLocalOrigin(null, 'localhost:5173')).toBe(true)
      expect(isValidLocalOrigin('', 'localhost:5173')).toBe(true)
      expect(isValidLocalOrigin('   ', 'localhost:5173')).toBe(true)
    })

    it('允许完全同协议、同主机、同有效端口的本机真同源 Origin', () => {
      expect(isValidLocalOrigin('http://localhost:5173', 'localhost:5173')).toBe(true)
      expect(isValidLocalOrigin('http://127.0.0.1:5173', '127.0.0.1:5173')).toBe(true)
      expect(isValidLocalOrigin('http://[::1]:5173', '[::1]:5173')).toBe(true)
      // 默认 80 端口与省略端口匹配
      expect(isValidLocalOrigin('http://localhost', 'localhost')).toBe(true)
      expect(isValidLocalOrigin('http://localhost:80', 'localhost')).toBe(true)
    })

    it('拒绝不同端口的跨源请求（即使均为 loopback）', () => {
      // 独立服务 5180 访问 5173 必须拒绝
      expect(isValidLocalOrigin('http://localhost:5180', 'localhost:5173')).toBe(false)
      expect(isValidLocalOrigin('http://127.0.0.1:18180', '127.0.0.1:5173')).toBe(false)
    })

    it('拒绝不同协议的跨源请求', () => {
      expect(isValidLocalOrigin('https://localhost:5173', 'localhost:5173')).toBe(false)
      expect(isValidLocalOrigin('ftp://localhost:5173', 'localhost:5173')).toBe(false)
    })

    it('拒绝不同主机名（即使同属 loopback）或外部与局域网 Origin', () => {
      expect(isValidLocalOrigin('http://127.0.0.1:5173', 'localhost:5173')).toBe(false)
      expect(isValidLocalOrigin('http://192.168.1.100:5173', 'localhost:5173')).toBe(false)
      expect(isValidLocalOrigin('https://evil.com', 'localhost:5173')).toBe(false)
      expect(isValidLocalOrigin('http://attacker.com:5173', 'localhost:5173')).toBe(false)
      expect(isValidLocalOrigin('null', 'localhost:5173')).toBe(false)
    })
  })

  describe('normalizeRequestPath & isAdminPath', () => {
    it('能识别标准 /admin 与 /admin/v1 路径', () => {
      expect(isAdminPath('/admin')).toBe(true)
      expect(isAdminPath('/admin/v1/session')).toBe(true)
      expect(isAdminPath('/admin/v1/model-connections')).toBe(true)
      expect(isAdminPath('/admin/v1/sql-specification')).toBe(true)
    })

    it('能识别并规范化百分号编码、重复斜杠及点段变形路径，防止绕过', () => {
      expect(isAdminPath('/%61%64%6d%69%6e/v1/session')).toBe(true)
      expect(isAdminPath('//admin//v1/session')).toBe(true)
      expect(isAdminPath('/foo/../admin/v1/session')).toBe(true)
      expect(isAdminPath('/admin/../admin/v1/session')).toBe(true)
    })

    it('不误判非 admin 业务路径', () => {
      expect(isAdminPath('/')).toBe(false)
      expect(isAdminPath('/api/open/demo/users')).toBe(false)
      expect(isAdminPath('/apps')).toBe(false)
      expect(isAdminPath('/datasources')).toBe(false)
      expect(isAdminPath('/call-logs')).toBe(false)
      expect(isAdminPath('/administrator-profile')).toBe(false)
    })
  })

  describe('checkAdminAccess', () => {
    it('非 admin 请求直接允许', () => {
      const res = checkAdminAccess({
        url: '/api/open/demo/users',
        socket: { remoteAddress: '192.168.1.200' },
        headers: { host: '192.168.1.100:5173' },
      })
      expect(res.allowed).toBe(true)
    })

    it('合法本机访问 admin 接口允许', () => {
      const res = checkAdminAccess({
        url: '/admin/v1/session',
        socket: { remoteAddress: '127.0.0.1' },
        headers: { host: '127.0.0.1:5173', origin: 'http://127.0.0.1:5173' },
      })
      expect(res.allowed).toBe(true)
    })

    it('当 Origin 缺失时支持普通非浏览器客户端访问', () => {
      const res = checkAdminAccess({
        url: '/admin/v1/session',
        socket: { remoteAddress: '127.0.0.1' },
        headers: { host: '127.0.0.1:5173' }, // 无 origin 头
      })
      expect(res.allowed).toBe(true)
    })

    it('存在多个 Host 头部或 Host 包含逗号分隔值时一律拒绝 (403)', () => {
      const res1 = checkAdminAccess({
        url: '/admin/v1/session',
        socket: { remoteAddress: '127.0.0.1' },
        headers: { host: ['127.0.0.1:5173', 'evil.com:5173'] },
      })
      expect(res1.allowed).toBe(false)
      expect(res1.status).toBe(403)
      expect(res1.reason).toContain('Host')

      const res2 = checkAdminAccess({
        url: '/admin/v1/session',
        socket: { remoteAddress: '127.0.0.1' },
        headers: { host: '127.0.0.1:5173, evil.com:5173' },
      })
      expect(res2.allowed).toBe(false)
      expect(res2.status).toBe(403)
      expect(res2.reason).toContain('Host')
    })

    it('存在多个 Origin 头部或 Origin 包含逗号分隔值时一律拒绝 (403)', () => {
      const res1 = checkAdminAccess({
        url: '/admin/v1/session',
        socket: { remoteAddress: '127.0.0.1' },
        headers: {
          host: '127.0.0.1:5173',
          origin: ['http://127.0.0.1:5173', 'http://attacker.com:5173'],
        },
      })
      expect(res1.allowed).toBe(false)
      expect(res1.status).toBe(403)
      expect(res1.reason).toContain('多个 Origin')

      const res2 = checkAdminAccess({
        url: '/admin/v1/session',
        socket: { remoteAddress: '127.0.0.1' },
        headers: {
          host: '127.0.0.1:5173',
          origin: 'http://127.0.0.1:5173, http://attacker.com:5173',
        },
      })
      expect(res2.allowed).toBe(false)
      expect(res2.status).toBe(403)
      expect(res2.reason).toContain('多个 Origin')
    })

    it('不同端口的本机请求拒绝 (如 5180 跨源请求 5173)', () => {
      const res = checkAdminAccess({
        url: '/admin/v1/session',
        socket: { remoteAddress: '127.0.0.1' },
        headers: {
          host: 'localhost:5173',
          origin: 'http://localhost:5180',
        },
      })
      expect(res.allowed).toBe(false)
      expect(res.status).toBe(403)
      expect(res.reason).toContain('端口')
    })

    it('不同协议的跨源请求拒绝 (如 https 跨源请求 http)', () => {
      const res = checkAdminAccess({
        url: '/admin/v1/session',
        protocol: 'http',
        socket: { remoteAddress: '127.0.0.1' },
        headers: {
          host: 'localhost:5173',
          origin: 'https://localhost:5173',
        },
      })
      expect(res.allowed).toBe(false)
      expect(res.status).toBe(403)
      expect(res.reason).toContain('协议')
    })

    it('拒绝来自局域网的 admin 请求（即使伪造 X-Forwarded-For 也无用）', () => {
      const res = checkAdminAccess({
        url: '/admin/v1/session',
        socket: { remoteAddress: '192.168.1.55' },
        headers: {
          'x-forwarded-for': '127.0.0.1',
          host: '127.0.0.1:5173',
          origin: 'http://127.0.0.1:5173',
        },
      })
      expect(res.allowed).toBe(false)
      expect(res.status).toBe(403)
      expect(res.reason).toContain('loopback')
    })

    it('拒绝来自局域网 Host 的 admin 请求', () => {
      const res = checkAdminAccess({
        url: '/admin/v1/session',
        socket: { remoteAddress: '127.0.0.1' },
        headers: { host: '192.168.1.100:5173' },
      })
      expect(res.allowed).toBe(false)
      expect(res.status).toBe(403)
      expect(res.reason).toContain('Host')
    })

    it('拒绝非法 Origin 的 admin 请求（CSRF 防护）', () => {
      const res = checkAdminAccess({
        url: '/admin/v1/session',
        socket: { remoteAddress: '127.0.0.1' },
        headers: { host: '127.0.0.1:5173', origin: 'http://attacker.com:5173' },
      })
      expect(res.allowed).toBe(false)
      expect(res.status).toBe(403)
      expect(res.reason).toContain('Origin')
    })

    it('对变形编码的 admin 路径同样进行防护并拦截 LAN 访问', () => {
      const res = checkAdminAccess({
        url: '/%61%64%6d%69%6e/v1/session',
        socket: { remoteAddress: '192.168.1.55' },
        headers: { host: '127.0.0.1:5173' },
      })
      expect(res.allowed).toBe(false)
      expect(res.status).toBe(403)
    })
  })
})
