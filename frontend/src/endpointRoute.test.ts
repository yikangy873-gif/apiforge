import { describe, expect, it } from 'vitest'
import {
  type PathMode,
  DEFAULT_PATH_MODE,
  DEFAULT_SUCCESS_HTTP_STATUS,
  COMMON_SUCCESS_HTTP_STATUSES,
  effectiveRequestPath,
  validSuccessHttpStatus,
  successHttpStatusError,
  customRequestPathError,
  isReservedRoute,
  shouldBypassProxy,
  endpointRouteErrors,
} from './endpointRoute'
import viteConfig from '../vite.config'

describe('endpointRoute - 路径与状态码契约', () => {
  describe('默认值与常用项', () => {
    it('提供默认 pathMode 和成功 HTTP 状态码', () => {
      expect(DEFAULT_PATH_MODE).toBe('prefixed')
      expect(DEFAULT_SUCCESS_HTTP_STATUS).toBe(200)
      expect(COMMON_SUCCESS_HTTP_STATUSES).toEqual([200, 201, 202])
    })
  })

  describe('effectiveRequestPath', () => {
    it('prefixed 模式与缺省模式派生 /api/open/{appCode}{path}', () => {
      expect(effectiveRequestPath('staff_app', { path: '/staff/query' })).toBe('/api/open/staff_app/staff/query')
      expect(effectiveRequestPath('staff_app', { pathMode: 'prefixed', path: '/staff/query' })).toBe('/api/open/staff_app/staff/query')
      expect(effectiveRequestPath('staff_app', { pathMode: 'prefixed', path: 'staff/query' })).toBe('/api/open/staff_app/staff/query')
    })

    it('custom 模式直接返回完整路径', () => {
      expect(effectiveRequestPath('staff_app', { pathMode: 'custom', path: '/staff/query' })).toBe('/staff/query')
      expect(effectiveRequestPath('staff_app', { pathMode: 'custom', path: '/partner/v1/orders' })).toBe('/partner/v1/orders')
      expect(effectiveRequestPath('staff_app', { pathMode: 'custom', path: '/api/staff/query' })).toBe('/api/staff/query')
    })
  })

  describe('validSuccessHttpStatus 与 successHttpStatusError', () => {
    it('允许 200..299 整数（排除 204、205）', () => {
      for (const code of [200, 201, 202, 203, 206, 207, 226, 299]) {
        expect(validSuccessHttpStatus(code)).toBe(true)
        expect(successHttpStatusError(code)).toBeNull()
      }
    })

    it('缺省 undefined 返回合法（由默认值 200 兜底）', () => {
      expect(successHttpStatusError(undefined)).toBeNull()
    })

    it('显式拒绝 204 和 205 并给出专属提示', () => {
      expect(validSuccessHttpStatus(204)).toBe(false)
      expect(validSuccessHttpStatus(205)).toBe(false)
      const err204 = successHttpStatusError(204)
      const err205 = successHttpStatusError(205)
      expect(err204).toContain('不支持204/205')
      expect(err205).toContain('不支持204/205')
    })

    it('拒绝非 200..299、小数、字符串、null 等非法值', () => {
      const invalidValues = [199, 300, 400, 500, 200.5, '200', null, NaN, Infinity, -200]
      for (const val of invalidValues) {
        expect(validSuccessHttpStatus(val)).toBe(false)
        expect(successHttpStatusError(val)).toBeTruthy()
      }
    })
  })

  describe('customRequestPathError 校验规则', () => {
    it('合法 custom 路径通过校验', () => {
      expect(customRequestPathError('/staff/query')).toBeNull()
      expect(customRequestPathError('/partner/v1/orders')).toBeNull()
      expect(customRequestPathError('/api/staff/query')).toBeNull()
      expect(customRequestPathError('/api/open/another/path')).toBeNull()
      expect(customRequestPathError('/v1/user_profile-2.0~test')).toBeNull()
    })

    it('必须以 / 开头，长度 2–256', () => {
      expect(customRequestPathError('')).toBeTruthy()
      expect(customRequestPathError('/')).toBeTruthy()
      expect(customRequestPathError('staff/query')).toBeTruthy()
      expect(customRequestPathError('/' + 'a'.repeat(256))).toBeTruthy()
    })

    it('拒绝绝对 URL、查询串、fragment、空白、% 编码、反斜杠、通配符、路径参数、重复斜杠、末尾斜杠、. / .. 段', () => {
      expect(customRequestPathError('http://example.com/api')).toBeTruthy()
      expect(customRequestPathError('/staff/query?id=1')).toBeTruthy()
      expect(customRequestPathError('/staff/query#top')).toBeTruthy()
      expect(customRequestPathError('/staff/ query')).toBeTruthy()
      expect(customRequestPathError('/staff/%20/query')).toBeTruthy()
      expect(customRequestPathError('/staff\\query')).toBeTruthy()
      expect(customRequestPathError('/staff/*/query')).toBeTruthy()
      expect(customRequestPathError('/staff/{id}')).toBeTruthy()
      expect(customRequestPathError('/staff/:id')).toBeTruthy()
      expect(customRequestPathError('/staff//query')).toBeTruthy()
      expect(customRequestPathError('/staff/query/')).toBeTruthy()
      expect(customRequestPathError('/staff/./query')).toBeTruthy()
      expect(customRequestPathError('/staff/../query')).toBeTruthy()
    })

    it('拒绝系统保留路径及其子路径', () => {
      const reservedPrefixes = [
        '/api/apps',
        '/api/datasources',
        '/api/sql',
        '/api/admin',
        '/error',
        '/actuator',
        '/apps',
        '/datasources',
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
        '/api',
        '/api/open',
      ]
      for (const prefix of reservedPrefixes) {
        expect(customRequestPathError(prefix)).toBeTruthy()
        expect(isReservedRoute(prefix)).toBe(true)
      }
      expect(customRequestPathError('/apps/123')).toBeTruthy()
      expect(customRequestPathError('/datasources/new')).toBeTruthy()
      expect(customRequestPathError('/assets/chunk.js')).toBeTruthy()
      expect(isReservedRoute('/apps/123')).toBe(true)
    })

    it('不将包含保留词前缀的合法段误判为保留路径', () => {
      expect(customRequestPathError('/apps-extra/query')).toBeNull()
      expect(isReservedRoute('/apps-extra/query')).toBe(false)
      expect(customRequestPathError('/datasource-stats/summary')).toBeNull()
      expect(isReservedRoute('/datasource-stats/summary')).toBe(false)
      expect(isReservedRoute('/call-logs')).toBe(true)
      expect(isReservedRoute('/call-logs/sub')).toBe(true)
      expect(isReservedRoute('/call-logs-extra')).toBe(false)
      expect(customRequestPathError('/call-logs')).toBeTruthy()
      expect(customRequestPathError('/call-logs-extra')).toBeNull()
    })
  })

  describe('shouldBypassProxy (Vite 同源代理规则)', () => {
    it('排除根页面、SPA 路径、静态资源与 Vite 内部路径', () => {
      expect(shouldBypassProxy('/')).toBe(true)
      expect(shouldBypassProxy('/?from=nav')).toBe(true)
      expect(shouldBypassProxy('/apps')).toBe(true)
      expect(shouldBypassProxy('/apps/app-1/endpoints')).toBe(true)
      expect(shouldBypassProxy('/datasources')).toBe(true)
      expect(shouldBypassProxy('/datasources/ds-1')).toBe(true)
      expect(shouldBypassProxy('/src/main.ts')).toBe(true)
      expect(shouldBypassProxy('/node_modules/vue/dist/vue.js')).toBe(true)
      expect(shouldBypassProxy('/assets/index-123.js')).toBe(true)
      expect(shouldBypassProxy('/@vite/client')).toBe(true)
      expect(shouldBypassProxy('/__vite/ping')).toBe(true)
      expect(shouldBypassProxy('/favicon.ico')).toBe(true)
      expect(shouldBypassProxy('/index.html')).toBe(true)
      expect(shouldBypassProxy('/call-logs')).toBe(true)
      expect(shouldBypassProxy('/call-logs/123')).toBe(true)
      expect(shouldBypassProxy('/call-logs?appId=app-1')).toBe(true)
      expect(shouldBypassProxy('/sql-specification')).toBe(true)
      expect(shouldBypassProxy('/model-services')).toBe(true)
      expect(shouldBypassProxy('/models')).toBe(true)
      expect(shouldBypassProxy('/cache-management')).toBe(true)
      expect(shouldBypassProxy('/cache-management/')).toBe(true)
    })

    it('对业务自定义路径、管理 API 与接口路径不 bypass，交由代理转发后端', () => {
      expect(shouldBypassProxy('/admin/v1/session')).toBe(false)
      expect(shouldBypassProxy('/admin/v1/model-connections')).toBe(false)
      expect(shouldBypassProxy('/admin/v1/sql-specification')).toBe(false)
      expect(shouldBypassProxy('/staff/query')).toBe(false)
      expect(shouldBypassProxy('/partner/v1/orders')).toBe(false)
      expect(shouldBypassProxy('/api/staff/query')).toBe(false)
      expect(shouldBypassProxy('/api/open/demo/staff')).toBe(false)
      expect(shouldBypassProxy('/api/apps')).toBe(false)
      expect(shouldBypassProxy('/apps-extra/query')).toBe(false)
      expect(shouldBypassProxy('/call-logs-extra')).toBe(false)
      expect(shouldBypassProxy('/call-logs-extra/query')).toBe(false)
      expect(shouldBypassProxy('/partner/orders.json')).toBe(false)
      expect(shouldBypassProxy('/__report/query')).toBe(false)
      expect(shouldBypassProxy('/src-extra/query')).toBe(false)
      expect(shouldBypassProxy('/@vite-extra/query')).toBe(false)
    })

    it('Vite proxy registers ^/admin/v1 before ^/ catch-all and targets agent service', () => {
      const proxyKeys = Object.keys(viteConfig.server?.proxy || {})
      expect(proxyKeys[0]).toBe('^/admin/v1')
      expect(proxyKeys[1]).toBe('^/')
      const adminProxy = (viteConfig.server?.proxy as any)?.['^/admin/v1']
      expect(adminProxy.target).toContain('18180')
    })

    it('Vite catch-all proxy forwards custom paths and bypasses frontend navigation', () => {
      const proxy = viteConfig.server?.proxy?.['^/']
      expect(proxy).toBeTypeOf('object')
      if (!proxy || typeof proxy === 'string') throw new Error('Missing custom route proxy')
      const bypass = proxy.bypass!
      expect(bypass({ url: '/staff/query' } as any, {} as any, proxy)).toBeUndefined()
      expect(bypass({ url: '/apps/a/endpoints/e?tab=docs' } as any, {} as any, proxy)).toBe('/apps/a/endpoints/e?tab=docs')
    })
  })

  it('validates save and draft-test route configuration without rewriting invalid values', () => {
    expect(endpointRouteErrors({ path: '/old' })).toEqual([])
    expect(endpointRouteErrors({ pathMode: 'custom', path: '/staff/query', successHttpStatus: 201 })).toEqual([])
    expect(endpointRouteErrors({ pathMode: 'other', path: '/x' })).toContain('路径模式须为默认前缀或自定义完整路径')
    expect(endpointRouteErrors({ pathMode: 'custom', path: '/api/apps' }).length).toBe(1)
    for (const successHttpStatus of [204, 205, null, '201', 201.1, 199, 300]) {
      expect(endpointRouteErrors({ path: '/x', successHttpStatus }).length).toBe(1)
    }
  })
})
