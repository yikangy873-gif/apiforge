import { describe, expect, it } from 'vitest'
import {
  parseCallLogsQuery,
  parsePageNumber,
  serializeCallLogsQuery,
  createRequestSequenceGuard,
  computePagination,
  normalizePageBound,
  deriveAppOptions,
  deriveEndpointOptions,
  MAX_SUPPORTED_PAGE,
} from './callLogsState'

describe('callLogsState - 独立调用日志状态与查询参数流转', () => {
  describe('parsePageNumber 严格校验正整数与防 Java offset 溢出', () => {
    it('合法正安全整数正常解析', () => {
      expect(parsePageNumber(1)).toBe(1)
      expect(parsePageNumber(2)).toBe(2)
      expect(parsePageNumber('2')).toBe(2)
      expect(parsePageNumber('50')).toBe(50)
      expect(parsePageNumber(MAX_SUPPORTED_PAGE)).toBe(MAX_SUPPORTED_PAGE)
      expect(parsePageNumber(String(MAX_SUPPORTED_PAGE))).toBe(MAX_SUPPORTED_PAGE)
    })

    it('拒绝带字母、小数、负数、前导零、非数值等不规范输入并回落 1', () => {
      expect(parsePageNumber('2abc')).toBe(1)
      expect(parsePageNumber('2.5')).toBe(1)
      expect(parsePageNumber(2.5)).toBe(1)
      expect(parsePageNumber('0')).toBe(1)
      expect(parsePageNumber(0)).toBe(1)
      expect(parsePageNumber('-5')).toBe(1)
      expect(parsePageNumber(-5)).toBe(1)
      expect(parsePageNumber('01')).toBe(1)
      expect(parsePageNumber('   ')).toBe(1)
      expect(parsePageNumber(null)).toBe(1)
      expect(parsePageNumber(undefined)).toBe(1)
      expect(parsePageNumber(NaN)).toBe(1)
      expect(parsePageNumber(Infinity)).toBe(1)
    })

    it('超出 Java 32位 signed int 偏移量范围（42949673）回落 1，避免 API 400', () => {
      expect(parsePageNumber(MAX_SUPPORTED_PAGE + 1)).toBe(1)
      expect(parsePageNumber(String(MAX_SUPPORTED_PAGE + 1))).toBe(1)
      expect(parsePageNumber('999999999999999')).toBe(1)
    })
  })

  describe('parseCallLogsQuery', () => {
    it('正确解析 URL query，未知 outcome 回落 all，页码严格解析', () => {
      const parsed1 = parseCallLogsQuery({
        appId: 'app-1',
        endpointId: 'ep-1',
        outcome: 'success',
        page: '3',
      })
      expect(parsed1).toEqual({
        appId: 'app-1',
        endpointId: 'ep-1',
        outcome: 'success',
        page: 3,
      })

      const parsedInvalid = parseCallLogsQuery({
        appId: '  ',
        endpointId: undefined,
        outcome: 'invalid_outcome',
        page: '2abc',
      })
      expect(parsedInvalid).toEqual({
        appId: '',
        endpointId: '',
        outcome: 'all',
        page: 1,
      })
    })
  })

  describe('normalizePageBound 越界页码校正', () => {
    it('page=999 且 total=1 时标记越界并校正为第 1 页', () => {
      const res = normalizePageBound(999, 1, 50)
      expect(res.isOutOfRange).toBe(true)
      expect(res.validPage).toBe(1)
    })

    it('page=999 且 total=0 时标记越界并校正为第 1 页', () => {
      const res = normalizePageBound(999, 0, 50)
      expect(res.isOutOfRange).toBe(true)
      expect(res.validPage).toBe(1)
    })

    it('page=2 且 total=105 时属于有效范围（共 3 页），不标记越界', () => {
      const res = normalizePageBound(2, 105, 50)
      expect(res.isOutOfRange).toBe(false)
      expect(res.validPage).toBe(2)
    })

    it('page=1 且 total=0 时属于有效范围', () => {
      const res = normalizePageBound(1, 0, 50)
      expect(res.isOutOfRange).toBe(false)
      expect(res.validPage).toBe(1)
    })
  })

  describe('deriveAppOptions 与 deriveEndpointOptions 历史选项保留', () => {
    const mockLogItems = [
      {
        id: 'log-1',
        appId: 'deleted-app-1',
        appName: '已下线员工应用',
        appCode: 'staff_archived',
        endpointId: 'deleted-ep-1',
        endpointName: '历史查询接口',
        method: 'POST',
        path: '/api/open/staff/archived',
      } as any,
    ]

    it('当前目录存在时正常列出', () => {
      const apps = [{ id: 'app-active', name: '现有应用', code: 'active_app' }] as any
      const opts = deriveAppOptions(apps, 'app-active', [])
      expect(opts).toHaveLength(1)
      expect(opts[0].id).toBe('app-active')
      expect(opts[0].isHistorical).toBe(false)
      expect(opts[0].label).toContain('现有应用')
    })

    it('选中已删除应用时自动补充历史选项，优先读取日志存储的元数据名称', () => {
      const apps = [{ id: 'app-active', name: '现有应用', code: 'active_app' }] as any
      const opts = deriveAppOptions(apps, 'deleted-app-1', mockLogItems)
      expect(opts).toHaveLength(2)
      const historicalOpt = opts.find(o => o.id === 'deleted-app-1')
      expect(historicalOpt).toBeDefined()
      expect(historicalOpt?.isHistorical).toBe(true)
      expect(historicalOpt?.label).toContain('已下线员工应用')
      expect(historicalOpt?.label).toContain('当前筛选')
    })

    it('选中已删除接口时自动补充历史选项，优先读取日志存储的方法与路径', () => {
      const endpoints = [{ id: 'ep-active', name: '现有接口', method: 'GET', path: '/active' }] as any
      const opts = deriveEndpointOptions(endpoints, 'deleted-ep-1', mockLogItems)
      expect(opts).toHaveLength(2)
      const historicalOpt = opts.find(o => o.id === 'deleted-ep-1')
      expect(historicalOpt).toBeDefined()
      expect(historicalOpt?.isHistorical).toBe(true)
      expect(historicalOpt?.label).toContain('历史查询接口')
      expect(historicalOpt?.label).toContain('POST /api/open/staff/archived')
      expect(historicalOpt?.label).toContain('当前筛选')
    })
  })

  describe('createRequestSequenceGuard', () => {
    it('避免过时旧异步响应覆盖新响应', () => {
      const guard = createRequestSequenceGuard()
      const seq1 = guard.next()
      const seq2 = guard.next()

      expect(guard.isLatest(seq1)).toBe(false)
      expect(guard.isLatest(seq2)).toBe(true)
    })

    it('invalidate 立即废弃当前所有正在进行的异步请求', () => {
      const guard = createRequestSequenceGuard()
      const seq1 = guard.next()
      expect(guard.isLatest(seq1)).toBe(true)

      guard.invalidate()
      expect(guard.isLatest(seq1)).toBe(false)
    })
  })

  describe('serializeCallLogsQuery', () => {
    it('序列化时过滤空值与默认值', () => {
      const q1 = serializeCallLogsQuery({
        appId: 'app-1',
        endpointId: 'ep-2',
        outcome: 'failed',
        page: 2,
      })
      expect(q1).toEqual({
        appId: 'app-1',
        endpointId: 'ep-2',
        outcome: 'failed',
        page: '2',
      })

      const qDefault = serializeCallLogsQuery({
        appId: '',
        endpointId: '',
        outcome: 'all',
        page: 1,
      })
      expect(qDefault).toEqual({})

      const qFuzzy = serializeCallLogsQuery({
        appId: '',
        endpointId: '',
        outcome: 'all',
        appKeyword: ' 订单 ',
        endpointKeyword: ' /order ',
        payloadKeyword: ' ORD-1 ',
        requestKeyword: ' REQ-1 ',
        responseKeyword: ' RESP-1 ',
        startTime: '2026-10-17T10:00',
        endTime: '2026-10-17T12:00',
        page: 1,
      })
      expect(qFuzzy).toEqual({
        appKeyword: '订单',
        endpointKeyword: '/order',
        payloadKeyword: 'ORD-1',
        requestKeyword: 'REQ-1',
        responseKeyword: 'RESP-1',
        startTime: '2026-10-17T10:00',
        endTime: '2026-10-17T12:00',
      })
      expect(parseCallLogsQuery(qFuzzy)).toEqual({
        appId: '',
        endpointId: '',
        outcome: 'all',
        page: 1,
        appKeyword: '订单',
        endpointKeyword: '/order',
        payloadKeyword: 'ORD-1',
        requestKeyword: 'REQ-1',
        responseKeyword: 'RESP-1',
        startTime: '2026-10-17T10:00',
        endTime: '2026-10-17T12:00',
      })
    })
  })

  describe('computePagination', () => {
    it('正确计算总页数、上一页/下一页可用性及 offset', () => {
      const p1 = computePagination({ total: 105, limit: 50, page: 1 })
      expect(p1.totalPages).toBe(3)
      expect(p1.hasPrev).toBe(false)
      expect(p1.hasNext).toBe(true)
      expect(p1.offset).toBe(0)

      const p2 = computePagination({ total: 105, limit: 50, page: 2 })
      expect(p2.hasPrev).toBe(true)
      expect(p2.hasNext).toBe(true)
      expect(p2.offset).toBe(50)

      const p3 = computePagination({ total: 105, limit: 50, page: 3 })
      expect(p3.hasPrev).toBe(true)
      expect(p3.hasNext).toBe(false)
      expect(p3.offset).toBe(100)

      const pEmpty = computePagination({ total: 0, limit: 50, page: 1 })
      expect(pEmpty.totalPages).toBe(1)
      expect(pEmpty.hasPrev).toBe(false)
      expect(pEmpty.hasNext).toBe(false)
    })
  })
})
