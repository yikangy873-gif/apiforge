import { describe, expect, it } from 'vitest'
import {
  DEFAULT_INVOKE_BODY,
  SAVE_DRAFT_NOTICE,
  SAVE_UNPUBLISH_CONFIRM,
  cellText,
  detailPublished,
  extractEndpointCalls,
  formatBlockReasons,
  formatCallAddress,
  callAddressOrigin,
  formatResponseBody,
  formatResultPayloadDisplay,
  invokeRequestPath,
  isUnsavedDraft,
  needsSaveDraftNotice,
  needsSaveUnpublishConfirm,
  normalizeEndpointCall,
  formatDurationMs,
  callRevisionLabel,
  callOutcome,
  normalizeCallLogsResult,
  openInvokePath,
  extractPlaceholderName,
  presentInvokeBody,
  publishAllowsInvoke,
  readCallAddress,
  readResponseShape,
  readResponseTemplate,
  readResultCodes,
  responseTemplateError,
  resultCodesForSave,
  responseTemplateForSave,
  revisionTestPassed,
  shouldRecordSavedTest,
  shouldShowInvoke,
  shortId,
  revisionLabel,
  summaryIsPublished,
  summaryResponseFormatLabel,
  VERSION_CONFLICT_MESSAGE,
  ROLLBACK_DRAFT_NOTICE,
  isVersionConflict,
  withRowVersion,
} from './call'
import { endpointStamp } from '../stamp'
import { buildOpenFetch } from '../api/client'

describe('调用地址', () => {
  it('员工查询拼成 POST /api/open/staff_query/staff/by-id，path 已有斜杠不再多加', () => {
    expect(openInvokePath('staff_query', '/staff/by-id')).toBe('/api/open/staff_query/staff/by-id')
    expect(formatCallAddress(null, 'staff_query', '/staff/by-id')).toBe('POST /api/open/staff_query/staff/by-id')
    expect(formatCallAddress(null, 'staff_query', '/staff/by-id')).not.toContain('//staff')
  })

  it('path 不以斜杠开头时补一个，其他应用也按同一规则拼', () => {
    expect(openInvokePath('orders', 'ship')).toBe('/api/open/orders/ship')
    expect(formatCallAddress(null, 'orders', '/ship')).toBe('POST /api/open/orders/ship')
  })

  it('响应里已有调用地址就用后端的，没有该字段也不抛', () => {
    expect(readCallAddress({ ok: true, blocked: false, message: '门禁打开' })).toBeNull()
    expect(readCallAddress(null)).toBeNull()
    expect(formatCallAddress('/api/open/other/x', 'staff_query', '/staff/by-id')).toBe('POST /api/open/other/x')
    expect(formatCallAddress('POST /api/open/staff_query/staff/by-id', 'staff_query', '/nope')).toBe(
      'POST /api/open/staff_query/staff/by-id',
    )
    expect(readCallAddress({ url: 'http://127.0.0.1:18080/api/open/staff_query/staff/by-id' })).toContain('/api/open/')
    expect(readCallAddress({ callUrl: 'POST http://127.0.0.1:18080/api/open/staff_query/staff/by-id', url: '/other' })).toBe(
      'POST http://127.0.0.1:18080/api/open/staff_query/staff/by-id',
    )
    expect(formatCallAddress('http://127.0.0.1:18080/api/open/staff_query/staff/by-id', 'x', '/y')).toBe(
      'POST http://127.0.0.1:18080/api/open/staff_query/staff/by-id',
    )
    expect(formatCallAddress('POST http://127.0.0.1:18080/api/open/staff_query/staff/by-id', 'x', '/y')).toBe(
      'POST http://127.0.0.1:18080/api/open/staff_query/staff/by-id',
    )
    expect(invokeRequestPath('POST http://127.0.0.1:18080/api/open/staff_query/staff/by-id')).toBe(
      '/api/open/staff_query/staff/by-id',
    )
  })

  it('试调用打到拼出来的路径，不包一层 payload', () => {
    const label = formatCallAddress(null, 'staff_query', '/staff/by-id')
    expect(invokeRequestPath(label)).toBe('/api/open/staff_query/staff/by-id')
    expect(DEFAULT_INVOKE_BODY).toBe('{}')
    expect(JSON.parse(DEFAULT_INVOKE_BODY)).toEqual({})
    expect(DEFAULT_INVOKE_BODY).not.toContain('payload')
  })

  it('从调用地址中解析绝对 http/https URL 的 origin，非绝对 http(s) 返回 null', () => {
    expect(callAddressOrigin('POST https://api.example.com:18443/api/open/a/b')).toBe('https://api.example.com:18443')
    expect(callAddressOrigin('GET http://127.0.0.1:18080/x?y=1')).toBe('http://127.0.0.1:18080')
    expect(callAddressOrigin('POST /api/open/a/b')).toBeNull()
    expect(callAddressOrigin('')).toBeNull()
    expect(callAddressOrigin('   ')).toBeNull()
    expect(callAddressOrigin('not a url')).toBeNull()
    expect(callAddressOrigin('POST https://')).toBeNull()
    expect(callAddressOrigin('ftp://example.com/file')).toBeNull()
    expect(callAddressOrigin('GET ftp://example.com/file')).toBeNull()
    expect(callAddressOrigin('https://api.example.com:18443/api/open/a/b')).toBe('https://api.example.com:18443')
    expect(callAddressOrigin('http://127.0.0.1:18080/x')).toBe('http://127.0.0.1:18080')
    expect(callAddressOrigin(null)).toBeNull()
    expect(callAddressOrigin(undefined)).toBeNull()
  })
})

describe('何时显示试调用', () => {
  it('只有 ok true 且 blocked false 才算这次发布成功', () => {
    expect(publishAllowsInvoke({ ok: true, blocked: false, message: '整份脚本已通过，发布门禁打开。' })).toBe(true)
    expect(publishAllowsInvoke({ ok: false, blocked: true, message: '整份脚本还没测过，不能发布。' })).toBe(false)
    expect(publishAllowsInvoke({ ok: true, blocked: true })).toBe(false)
    expect(publishAllowsInvoke({ ok: false, blocked: false })).toBe(false)
    expect(publishAllowsInvoke({ ok: true })).toBe(false)
    expect(publishAllowsInvoke(null)).toBe(false)
    expect(publishAllowsInvoke({ message: '调用地址' })).toBe(false)
  })

  it('详情里没有已发布标记时，测试通过也不显示；不靠本地假装', () => {
    const passed = { testStatus: 'passed', path: '/staff/by-id', outputFields: ['staff_name'] }
    expect(detailPublished(passed)).toBe(false)
    expect(shouldShowInvoke(false, passed)).toBe(false)
    expect(detailPublished({ published: false, testStatus: 'passed' })).toBe(false)
    expect(detailPublished({ published: true })).toBe(true)
    expect(detailPublished({ callUrl: '/api/open/staff_query/staff/by-id' })).toBe(true)
    expect(shouldShowInvoke(true, passed)).toBe(true)
    expect(shouldShowInvoke(false, { published: true })).toBe(true)
  })
})

describe('试调用结果', () => {
  it('rows 用对象的键当列，空数组写没有行，失败用后端原因，不造行', () => {
    const view = presentInvokeBody({
      rows: [{ staff_id: 1, staff_name: '张三' }],
    })
    expect(view).toEqual({
      kind: 'table',
      columns: ['staff_id', 'staff_name'],
      rows: [{ staff_id: 1, staff_name: '张三' }],
    })
    expect(presentInvokeBody({ rows: [] })).toEqual({ kind: 'empty' })
    expect(presentInvokeBody({ reason: '接口未发布' })).toEqual({ kind: 'error', reason: '接口未发布' })
    expect(presentInvokeBody({ message: '找不到已发布接口' }).kind).toBe('error')
    const missing = presentInvokeBody({})
    expect(missing.kind).toBe('error')
    if (missing.kind === 'error') expect(missing.reason).not.toContain('张三')
    expect(cellText(1)).toBe('1')
    expect(cellText(null)).toBe('')
  })

  it('数组、单条对象和 null 按响应本身展示，不把 rows 包拆成第一条', () => {
    expect(presentInvokeBody([{ staff_id: 1, staff_name: '张三' }])).toEqual({
      kind: 'table',
      columns: ['staff_id', 'staff_name'],
      rows: [{ staff_id: 1, staff_name: '张三' }],
    })
    expect(presentInvokeBody([])).toEqual({ kind: 'empty' })
    expect(presentInvokeBody(null)).toEqual({ kind: 'empty' })
    expect(presentInvokeBody({ staff_id: 1, staff_name: '张三' })).toEqual({
      kind: 'table',
      columns: ['staff_id', 'staff_name'],
      rows: [{ staff_id: 1, staff_name: '张三' }],
    })
    const wrapped = '{"rows":[{"staff_id":1,"staff_name":"张三"}]}'
    expect(formatResponseBody(wrapped)).toBe(JSON.stringify(JSON.parse(wrapped), null, 2))
    expect(formatResponseBody(wrapped)).toContain('"rows"')
    expect(formatResponseBody('不是 JSON')).toBe('不是 JSON')
    expect(formatResponseBody('null')).toBe('null')
  })
})

describe('返回外形', () => {
  it('只认 rows、array、object，详情里没有该字段时不当成已保存', () => {
    expect(readResponseShape({ responseShape: 'object', published: true })).toBe('object')
    expect(readResponseShape({ responseShape: 'array' })).toBe('array')
    expect(readResponseShape({ responseShape: 'rows' })).toBe('rows')
    expect(readResponseShape({ published: true, publishedAt: '2026-10-08T22:20:21+08:00' })).toBeNull()
    expect(readResponseShape({ responseShape: 'first' })).toBeNull()
    expect(readResponseShape(null)).toBeNull()
  })
})

describe('返回外壳', () => {
  it('{"data": {{data}}} 通过，引号里的 {{data}} 和两处 {{data}} 被拒绝', () => {
    expect(responseTemplateError('{"data": {{data}}}')).toBeNull()
    expect(responseTemplateForSave('{"data": {{data}}}')).toBe('{"data": {{data}}}')
    const quoted = responseTemplateError('{"data": "{{data}}"}')
    expect(quoted).toBeTruthy()
    expect(quoted).toContain('引号')
    const doubled = responseTemplateError('{"a": {{data}}, "b": {{data}}}')
    expect(doubled).toBeTruthy()
    expect(doubled).toContain('一处')
    expect(responseTemplateError('{{"data": "{{data}}"}}')).toContain('引号')
    expect(responseTemplateError('{"data": null}')).toContain('{{data}}')
  })

  it('空白算空并交空字符串；详情没有该字段时不假装已填', () => {
    expect(responseTemplateError('   ')).toBeNull()
    expect(responseTemplateError('')).toBeNull()
    expect(responseTemplateForSave('  \n')).toBe('')
    expect(readResponseTemplate({ responseShape: 'object' })).toBeNull()
    expect(readResponseTemplate({ responseTemplate: '{"data": {{data}}}' })).toBe('{"data": {{data}}}')
    expect(readResponseTemplate({ responseTemplate: '' })).toBe('')
    expect(readResponseTemplate(null)).toBeNull()
  })

  it('{{data}} 和 {{dataObj}} 通过；零处、两处、引号里的 {{data}}、{{1bad}} 被拒绝', () => {
    expect(responseTemplateError('{"data": {{data}}}')).toBeNull()
    expect(responseTemplateError('{{data}}')).toBeNull()
    expect(responseTemplateError('{"dataObj": {{dataObj}}}')).toBeNull()
    expect(responseTemplateError('{{dataObj}}')).toBeNull()
    expect(responseTemplateError('{"Data": {{Data}}}')).toBeNull()
    expect(responseTemplateError('{"_x": {{_x}}}')).toBeNull()

    const missing = responseTemplateError('{"data": null}')
    expect(missing).toBeTruthy()
    expect(missing).toContain('{{data}}')
    expect(responseTemplateError('{"a": 1}')).toBeTruthy()

    const doubled = responseTemplateError('{"a": {{data}}, "b": {{dataObj}}}')
    expect(doubled).toBeTruthy()
    expect(doubled).toContain('一处')

    const quoted = responseTemplateError('{"data": "{{data}}"}')
    expect(quoted).toBeTruthy()
    expect(quoted).toContain('引号')

    const bad = responseTemplateError('{"data": {{1bad}}}')
    expect(bad).toBeTruthy()
    expect(bad).toContain('名字')
    expect(responseTemplateError('{{1bad}}')).toBeTruthy()
    expect(responseTemplateError('{"x": {{data-obj}}}')).toContain('名字')
    expect(responseTemplateError('{{}}')).toContain('名字')
    expect(responseTemplateError('{"x": {{ data }}}')).toContain('名字')

    expect(responseTemplateError('{"a":"pre\\"{{data}}"}')).toContain('引号')
    expect(responseTemplateError('{"a":"pre\\"", "b": {{data}}}')).toBeNull()
  })
})

describe('结果码', () => {
  it('没存就用默认，存了的原样显示，空白按默认保存', () => {
    expect(readResultCodes({})).toEqual({
      successCode: '0000',
      successMessage: '成功',
      failureCode: '9999',
      failureMessage: '失败',
    })
    expect(readResultCodes({ successCode: '1000', successMessage: ' 好 ', failureCode: '', failureMessage: '出错' })).toEqual({
      successCode: '1000',
      successMessage: ' 好 ',
      failureCode: '9999',
      failureMessage: '出错',
    })
    expect(resultCodesForSave({
      successCode: '  ',
      successMessage: '',
      failureCode: '1001',
      failureMessage: '不行',
    })).toEqual({
      successCode: '0000',
      successMessage: '成功',
      failureCode: '1001',
      failureMessage: '不行',
    })
  })
})

describe('结果码外壳试调用', () => {
  it('code 0000 成功：绿色 message + data 进表格', () => {
    const view = presentInvokeBody(
      { code: '0000', message: '成功', data: { staff_id: 1, staff_name: '张三' } },
      { successCode: '0000', failureCode: '9999', dataKey: 'data' },
    )
    expect(view).toEqual({
      kind: 'table',
      columns: ['staff_id', 'staff_name'],
      rows: [{ staff_id: 1, staff_name: '张三' }],
      message: '成功',
    })
  })

  it('自定义成功码也判成功，占位字段不是 data 时取对应字段', () => {
    const view = presentInvokeBody(
      { code: '1000', message: '好', dataObj: { staff_id: 2, staff_name: '李四' } },
      { successCode: '1000', failureCode: '9999', dataKey: 'dataObj' },
    )
    expect(view).toEqual({
      kind: 'table',
      columns: ['staff_id', 'staff_name'],
      rows: [{ staff_id: 2, staff_name: '李四' }],
      message: '好',
    })
    expect(extractPlaceholderName('{"dataObj": {{dataObj}}}')).toBe('dataObj')
    expect(extractPlaceholderName('{"data": {{data}}}')).toBe('data')
    expect(extractPlaceholderName('')).toBeNull()
  })

  it('code 9999 失败：红色 message，不展示 data', () => {
    const view = presentInvokeBody(
      { code: '9999', message: '缺少参数 staff_id', data: null },
      { successCode: '0000', failureCode: '9999' },
    )
    expect(view).toEqual({ kind: 'error', reason: '缺少参数 staff_id' })
  })

  it('成功且 data 为 null：绿色 message + 没有行', () => {
    const view = presentInvokeBody(
      { code: '0000', message: '成功', data: null },
      { successCode: '0000', failureCode: '9999', dataKey: 'data' },
    )
    expect(view).toEqual({ kind: 'empty', message: '成功' })
  })

  it('成功且 data 为 []：绿色 message + 没有行，不当失败', () => {
    const view = presentInvokeBody(
      { code: '0000', message: '成功', data: [] },
      { successCode: '0000', failureCode: '9999', dataKey: 'data' },
    )
    expect(view).toEqual({ kind: 'empty', message: '成功' })
    expect(view.kind).not.toBe('error')
  })

  it('{"rows":[]} 与顶层 [] 都是 empty；object 无行仍 empty', () => {
    expect(presentInvokeBody({ rows: [] })).toEqual({ kind: 'empty' })
    expect(presentInvokeBody([])).toEqual({ kind: 'empty' })
    expect(presentInvokeBody(null)).toEqual({ kind: 'empty' })
    const nested = presentInvokeBody(
      { code: '0000', message: '成功', data: { rows: [] } },
      { successCode: '0000', failureCode: '9999', dataKey: 'data' },
    )
    expect(nested).toEqual({ kind: 'empty', message: '成功' })
  })
})

describe('草稿测试与保存草稿确认', () => {
  it('编辑与已保存不同时是未保存草稿，不记入已保存测试', () => {
    expect(isUnsavedDraft('a', 'b')).toBe(true)
    expect(isUnsavedDraft('same', 'same')).toBe(false)
    expect(shouldRecordSavedTest('same', 'same')).toBe(true)
    expect(shouldRecordSavedTest('draft', 'saved')).toBe(false)
    expect(shouldRecordSavedTest('x', '')).toBe(false)
  })

  it('已发布且内容有变才要保存草稿确认；不再声称会下线', () => {
    expect(needsSaveDraftNotice(true, 'new', 'old')).toBe(true)
    expect(needsSaveUnpublishConfirm(true, 'new', 'old')).toBe(true)
    expect(needsSaveDraftNotice(true, 'same', 'same')).toBe(false)
    expect(needsSaveDraftNotice(false, 'new', 'old')).toBe(false)
    expect(SAVE_DRAFT_NOTICE).toContain('线上仍继续跑当前已发布版本')
    expect(SAVE_DRAFT_NOTICE).toContain('确定保存吗？')
    expect(SAVE_DRAFT_NOTICE).not.toContain('会下线')
    expect(SAVE_UNPUBLISH_CONFIRM).toBe(SAVE_DRAFT_NOTICE)
  })

  it('相同配置指纹稳定，SQL 修改触发草稿确认', () => {
    const base = {
      path: '/x',
      method: 'POST' as const,
      datasourceId: 'ds1',
      jsonExample: '{}',
      params: [] as { sourceKey: string; name: string; type: 'string'; required: boolean }[],
      sql: 'SELECT 1',
      timeoutSec: 5,
      maxReturnRows: 10,
      maxAffectedRows: 1,
    }
    const a = endpointStamp(base)
    const b = endpointStamp({ ...base, sql: 'SELECT 2' })
    expect(a).not.toBe(b)
    expect(needsSaveDraftNotice(true, a, b)).toBe(true)
    const withShell = endpointStamp({ ...base })
    expect(withShell).toBe(a)
  })

  it('发布展示用 revision 对齐，未保存或未测不算本地通过', () => {
    expect(revisionTestPassed({
      unsaved: false, testStatus: 'passed', revisionId: 'r1', testedRevisionId: 'r1',
    })).toBe(true)
    expect(revisionTestPassed({
      unsaved: true, testStatus: 'passed', revisionId: 'r1', testedRevisionId: 'r1',
    })).toBe(false)
    expect(revisionTestPassed({
      unsaved: false, testStatus: 'passed', revisionId: 'r1', testedRevisionId: 'r2',
    })).toBe(false)
    expect(revisionTestPassed({
      unsaved: false, testStatus: 'failed', revisionId: 'r1', testedRevisionId: 'r1',
    })).toBe(false)
    expect(formatBlockReasons([{ code: 'TEST_REQUIRED', message: '整份脚本还没测过' }])).toEqual([
      'TEST_REQUIRED：整份脚本还没测过',
    ])
    expect(formatBlockReasons([], '门禁未过')).toEqual(['门禁未过'])
    expect(shortId('ca6d721f-5bfd-4c1f')).toBe('ca6d721f')
    expect(shortId('')).toBe('—')
    expect(revisionLabel('2026-10-09T06:12:34.000Z')).toBe('2026-10-09T06:12:34.000Z')
    expect(revisionLabel('2026-10-09 14:23')).toBe('2026-10-09 14:23')
    expect(revisionLabel('ca6d721f-5bfd-4c1f')).toBe('ca6d721f')
    expect(revisionLabel('')).toBe('—')
  })
})

describe('试调用 method / 参数来源（S07）', () => {
  it('GET 把 payload 放进 query，不发 JSON body', () => {
    const built = buildOpenFetch('/api/open/staff_query/staff/by-id', 'GET', { staff_id: '1' })
    expect(built.init.method).toBe('GET')
    expect(built.url).toContain('/api/open/staff_query/staff/by-id?')
    expect(built.url).toContain('staff_id=1')
    expect(built.init.body).toBeUndefined()
  })

  it('POST 仍发 JSON body，不写死路径', () => {
    const built = buildOpenFetch('/api/open/staff_query/staff/by-id', 'POST', { staff_id: '1' })
    expect(built.init.method).toBe('POST')
    expect(built.url).toBe('/api/open/staff_query/staff/by-id')
    expect(built.init.body).toBe(JSON.stringify({ staff_id: '1' }))
  })

  it('formatCallAddress 跟随 GET method', () => {
    expect(formatCallAddress(null, 'staff_query', '/staff/by-id', 'GET')).toBe(
      'GET /api/open/staff_query/staff/by-id',
    )
  })
})

describe('接口列表摘要展示', () => {
  it('缺 published 当未发布；已发布绿文案依据；返回格式缺字段显示 —', () => {
    expect(summaryIsPublished({})).toBe(false)
    expect(summaryIsPublished({ published: true })).toBe(true)
    expect(summaryIsPublished({ publishedAt: '2026-10-09T10:00:00+08:00' })).toBe(true)
    expect(summaryResponseFormatLabel({})).toBe('—')
    expect(summaryResponseFormatLabel({ responseShape: 'object' })).toBe('单条')
    expect(summaryResponseFormatLabel({ responseShape: 'array' })).toBe('列表')
    expect(summaryResponseFormatLabel({ responseShape: 'rows' })).toBe('rows')
    expect(summaryResponseFormatLabel({ responseShape: 'object', hasTemplate: true })).toBe('单条 · 带外壳')
    expect(summaryResponseFormatLabel({ responseTemplate: '{"data": {{data}}}' })).toBe('带外壳')
  })
})

describe('调用记录规范化', () => {
  it('抽出 calls/items/裸数组；失败行标记；别名兼容', () => {
    expect(extractEndpointCalls({ calls: [{ time: 't1' }] })).toHaveLength(1)
    expect(extractEndpointCalls({ items: [1, 2] })).toEqual([1, 2])
    expect(extractEndpointCalls([])).toEqual([])
    expect(extractEndpointCalls(null)).toEqual([])
    const n = normalizeEndpointCall({
      createdAt: '2026-10-09T10:00:00+08:00',
      method: 'POST',
      path: '/staff/by-id',
      clientIp: '127.0.0.1',
      requestParams: { staff_id: '1' },
      outcome: 'failed',
      code: '9999',
      status: 400,
      duration: 12,
      rowCount: 0,
      reason: '缺少参数',
    })
    expect(n.failed).toBe(true)
    expect(n.result).toBe('失败')
    expect(n.clientAddress).toBe('127.0.0.1')
    expect(n.params).toEqual({ staff_id: '1' })
    expect(n.httpStatus).toBe(400)
    expect(n.durationMs).toBe(12)
    expect(n.failureReason).toBe('缺少参数')
    const ok = normalizeEndpointCall({ time: 't', result: 'success', httpStatus: 200 })
    expect(ok.failed).toBe(false)
    expect(ok.result).toBe('成功')
  })

  it('reads Bay call-log field names', () => {
    const n = normalizeEndpointCall({
      at: '2026-10-09T10:00:00+08:00',
      method: 'POST',
      path: '/staff/by-id',
      clientAddress: '127.0.0.1',
      requestParams: { staff_id: '1' },
      outcome: 'failed',
      resultCode: '9999',
      httpStatus: 400,
      durationMs: 12,
      rowCount: 0,
      errorMessage: '缺少参数 staff_id',
    })
    expect(n.time).toContain('2026')
    expect(n.result).toBe('失败')
    expect(n.code).toBe('9999')
    expect(n.failureReason).toBe('缺少参数 staff_id')
    expect(n.failed).toBe(true)
    expect(n.params).toEqual({ staff_id: '1' })
  })

})

describe('乐观锁与历史回退（前端）', () => {
  it('PUT 体附带详情 rowVersion；缺省不加字段', () => {
    const body = { name: 'x', path: '/a', method: 'POST' as const }
    expect(withRowVersion(body, 3)).toEqual({ ...body, rowVersion: 3 })
    expect(withRowVersion(body, null)).toEqual(body)
    expect(withRowVersion(body, undefined)).toEqual(body)
    expect('rowVersion' in withRowVersion(body, null)).toBe(false)
  })

  it('409 + VERSION_CONFLICT / field=rowVersion 判定为冲突', () => {
    expect(isVersionConflict({ status: 409, code: 'VERSION_CONFLICT' })).toBe(true)
    expect(isVersionConflict({ status: 409, field: 'rowVersion' })).toBe(true)
    expect(isVersionConflict({ status: 409, code: 'PUBLISH_BLOCKED' })).toBe(false)
    expect(isVersionConflict({ status: 400, code: 'VERSION_CONFLICT' })).toBe(false)
    expect(isVersionConflict({ status: 409 })).toBe(false)
  })

  it('冲突与回退提示文案固定', () => {
    expect(VERSION_CONFLICT_MESSAGE).toBe('配置已被他人更新，请刷新后重试')
    expect(ROLLBACK_DRAFT_NOTICE).toContain('新草稿')
    expect(ROLLBACK_DRAFT_NOTICE).toContain('未测')
    expect(ROLLBACK_DRAFT_NOTICE).toContain('线上已发布版本不变')
  })
})

describe('结果区 data 展示', () => {
  it('有 data 时优先展示 code/message/data 信封', () => {
    const view = formatResultPayloadDisplay({
      code: '0000',
      message: '成功',
      data: { staff_id: 1, staff_name: '张三' },
      outcome: 'passed',
    })
    expect(view.hasData).toBe(true)
    expect(view.waitingData).toBe(false)
    expect(view.json).toContain('"staff_name": "张三"')
    expect(view.json).toContain('"code": "0000"')
    expect(view.json).not.toContain('"outcome"')
  })

  it('测试结果暂无 data 时展示完整 JSON，并标记 waitingData', () => {
    const raw = {
      outcome: 'passed',
      committed: false,
      rolledBack: true,
      outputFields: ['staff_id', 'staff_name'],
      statements: [],
    }
    const view = formatResultPayloadDisplay({ ...raw, raw, unreachable: false })
    expect(view.hasData).toBe(false)
    expect(view.waitingData).toBe(true)
    expect(view.json).toContain('"outcome": "passed"')
    expect(view.json).toContain('"outputFields"')
  })

  it('data 为 null 也算有 data，展示信封', () => {
    const view = formatResultPayloadDisplay({ code: '0000', message: '成功', data: null })
    expect(view.hasData).toBe(true)
    expect(view.waitingData).toBe(false)
    expect(view.json).toContain('"data": null')
  })
})

describe('独立调用日志与状态/耗时契约', () => {
  it('formatDurationMs 正常显示 0 ms，缺省显示 —', () => {
    expect(formatDurationMs(0)).toBe('0 ms')
    expect(formatDurationMs(15)).toBe('15 ms')
    expect(formatDurationMs(null)).toBe('—')
    expect(formatDurationMs(undefined)).toBe('—')
    expect(formatDurationMs(NaN)).toBe('—')
  })

  it('callRevisionLabel 优先展示 vN，无版本号展示“历史版本”', () => {
    expect(callRevisionLabel(1)).toBe('v1')
    expect(callRevisionLabel(42)).toBe('v42')
    expect(callRevisionLabel(null, 'uuid-123')).toBe('历史版本')
    expect(callRevisionLabel(undefined)).toBe('历史版本')
    expect(callRevisionLabel(-1)).toBe('历史版本')
  })

  it('callOutcome 与 normalizeEndpointCall 支持中英文结果且成功不误判为红色失败', () => {
    // 1. 中英文成功
    for (const val of ['success', 'ok', 'passed', '成功']) {
      expect(callOutcome({ outcome: val })).toBe('success')
      const n = normalizeEndpointCall({ outcome: val, httpStatus: 200, durationMs: 0 })
      expect(n.outcome).toBe('success')
      expect(n.result).toBe('成功')
      expect(n.failed).toBe(false)
      expect(n.durationMs).toBe(0)
      expect(n.durationLabel).toBe('0 ms')
    }

    // 2. 中英文失败
    for (const val of ['failed', 'failure', 'error', '失败']) {
      expect(callOutcome({ outcome: val })).toBe('failed')
      const n = normalizeEndpointCall({ outcome: val, httpStatus: 500, durationMs: 120 })
      expect(n.outcome).toBe('failed')
      expect(n.result).toBe('失败')
      expect(n.failed).toBe(true)
      expect(n.durationMs).toBe(120)
      expect(n.durationLabel).toBe('120 ms')
    }

    // 3. 中英文未知 (unknown)
    for (const val of ['unknown', '未知']) {
      expect(callOutcome({ outcome: val })).toBe('unknown')
      const n = normalizeEndpointCall({ outcome: val, httpStatus: 200 })
      expect(n.outcome).toBe('unknown')
      expect(n.result).toBe('未知')
      expect(n.failed).toBe(false)
    }

    // 4. HTTP 状态码回退推断
    expect(callOutcome({ httpStatus: 201 })).toBe('success')
    expect(callOutcome({ httpStatus: 404 })).toBe('failed')
  })

  it('normalizeCallLogsResult 保留完整元数据、版本、脱敏参数与 total', () => {
    const raw = {
      items: [
        {
          id: 'log-001',
          at: '2026-10-14T11:00:00+08:00',
          appId: 'app-1',
          appCode: 'staff_app',
          appName: '员工应用',
          endpointId: 'ep-1',
          endpointName: '员工查询',
          method: 'POST',
          path: '/api/open/staff_app/staff/query',
          revisionId: 'rev-uuid-1',
          revisionNumber: 2,
          clientAddress: '192.168.1.100',
          requestParams: { staff_id: '101', token: '***' },
          outcome: 'success',
          resultCode: '0000',
          httpStatus: 200,
          durationMs: 0,
          rowCount: 5,
          errorMessage: null,
          errorId: null,
          test: false,
          source: 'published',
        },
      ],
      total: 1,
      limit: 50,
      offset: 0,
    }

    const res = normalizeCallLogsResult(raw)
    expect(res.total).toBe(1)
    expect(res.limit).toBe(50)
    expect(res.offset).toBe(0)
    expect(res.items).toHaveLength(1)

    const item = res.items[0]
    expect(item.id).toBe('log-001')
    expect(item.appId).toBe('app-1')
    expect(item.appCode).toBe('staff_app')
    expect(item.appName).toBe('员工应用')
    expect(item.endpointId).toBe('ep-1')
    expect(item.endpointName).toBe('员工查询')
    expect(item.method).toBe('POST')
    expect(item.path).toBe('/api/open/staff_app/staff/query')
    expect(item.revisionId).toBe('rev-uuid-1')
    expect(item.revisionNumber).toBe(2)
    expect(item.revisionLabel).toBe('v2')
    expect(item.clientAddress).toBe('192.168.1.100')
    expect(item.params).toEqual({ staff_id: '101', token: '***' })
    expect(item.outcome).toBe('success')
    expect(item.result).toBe('成功')
    expect(item.failed).toBe(false)
    expect(item.durationMs).toBe(0)
    expect(item.durationLabel).toBe('0 ms')
    expect(item.source).toBe('published')
  })

  it('normalizeEndpointCall preserves raw responseBody types (null, false, 0, empty string, array, object) and undefined when missing', () => {
    // Missing field
    const missing = normalizeEndpointCall({ id: '1' })
    expect(missing.responseBody).toBeUndefined()

    // Explicit undefined
    const explicitUndef = normalizeEndpointCall({ id: '2', responseBody: undefined })
    expect(explicitUndef.responseBody).toBeUndefined()

    // Raw null
    const rawNull = normalizeEndpointCall({ id: '3', responseBody: null })
    expect(rawNull.responseBody).toBeNull()

    // Raw false
    const rawFalse = normalizeEndpointCall({ id: '4', responseBody: false })
    expect(rawFalse.responseBody).toBe(false)

    // Raw 0
    const rawZero = normalizeEndpointCall({ id: '5', responseBody: 0 })
    expect(rawZero.responseBody).toBe(0)

    // Raw empty string
    const rawEmptyStr = normalizeEndpointCall({ id: '6', responseBody: '' })
    expect(rawEmptyStr.responseBody).toBe('')

    // Raw string
    const rawStr = normalizeEndpointCall({ id: '7', responseBody: 'plain-text' })
    expect(rawStr.responseBody).toBe('plain-text')

    // Raw array
    const rawArr = normalizeEndpointCall({ id: '8', responseBody: [{ id: 1 }, { id: 2 }] })
    expect(rawArr.responseBody).toEqual([{ id: 1 }, { id: 2 }])

    // Raw object with desensitized tokens and unmasked phone
    const rawObj = normalizeEndpointCall({
      id: '9',
      responseBody: {
        code: '0000',
        phone: '13800000000',
        token: '***',
        nested: { password: '***', staff_phone: '13911112222' },
      },
    })
    expect(rawObj.responseBody).toEqual({
      code: '0000',
      phone: '13800000000',
      token: '***',
      nested: { password: '***', staff_phone: '13911112222' },
    })

    // Alias response
    const aliasResponse = normalizeEndpointCall({ id: '10', response: { echoed: true } })
    expect(aliasResponse.responseBody).toEqual({ echoed: true })

    // Alias responsePayload
    const aliasPayload = normalizeEndpointCall({ id: '11', responsePayload: [100] })
    expect(aliasPayload.responseBody).toEqual([100])
  })
})
