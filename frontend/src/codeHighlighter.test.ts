import { describe, expect, it } from 'vitest'
import { highlightCodeToLines, tokenizeCode } from './codeHighlighter'

describe('codeHighlighter', () => {
  it('tokenizes SQL keywords, parameters, and identifiers correctly', () => {
    const sql = `SELECT
  s.staff_id,
  s.staff_name
FROM
  ids_busi.bfm_staff s
WHERE
  s.phone = :phone
ORDER BY
  s.staff_id`

    const lines = highlightCodeToLines(sql, 'sql')
    expect(lines.length).toBe(9)

    // SELECT is keyword
    expect(lines[0][0]).toEqual({ text: 'SELECT', kind: 'keyword' })

    // WHERE is keyword, :phone is param
    const whereLineTokens = lines[6]
    const paramToken = whereLineTokens.find(t => t.text === ':phone')
    expect(paramToken).toEqual({ text: ':phone', kind: 'param' })

    const equalToken = whereLineTokens.find(t => t.text === '=')
    expect(equalToken).toEqual({ text: '=', kind: 'operator' })
  })

  it('tokenizes Groovy keywords, methods, builtins, and properties correctly', () => {
    const groovy = `def info = rows.collect { [
  staffName: it.staff_name,
  staffId: it.staff_id
] };
return [
  code: 200,
  success: true,
  data: [
    resultCode: '0',
    resultMessage: '处理成功',
    info: info
  ],
  msg: '操作成功'
]`

    const lines = highlightCodeToLines(groovy, 'groovy')
    expect(lines.length).toBe(14)

    // def keyword, rows builtin, collect method
    const line1 = lines[0]
    expect(line1.some(t => t.text === 'def' && t.kind === 'keyword')).toBe(true)
    expect(line1.some(t => t.text === 'rows' && t.kind === 'builtin')).toBe(true)
    expect(line1.some(t => t.text === 'collect' && t.kind === 'method')).toBe(true)

    // staffName property, it builtin
    const line2 = lines[1]
    expect(line2.some(t => t.text === 'staffName' && t.kind === 'property')).toBe(true)
    expect(line2.some(t => t.text === 'it' && t.kind === 'builtin')).toBe(true)

    // return keyword, code property, 200 number, true literal
    const line6 = lines[5]
    expect(line6.some(t => t.text === 'code' && t.kind === 'property')).toBe(true)
    expect(line6.some(t => t.text === '200' && t.kind === 'number')).toBe(true)

    // strings in line 9 and 10
    const line9 = lines[8]
    expect(line9.some(t => t.text === "'0'" && t.kind === 'string')).toBe(true)
  })

  it('handles empty string safely', () => {
    expect(highlightCodeToLines('', 'sql')).toEqual([])
    expect(tokenizeCode('', 'groovy')).toEqual([])
  })

  it('handles JSON highlighting', () => {
    const json = `{\n  "code": 200,\n  "msg": "ok"\n}`
    const lines = highlightCodeToLines(json, 'json')
    expect(lines.length).toBe(4)
    expect(lines[1].some(t => t.text === '"code"' && t.kind === 'property')).toBe(true)
    expect(lines[1].some(t => t.text === '200' && t.kind === 'number')).toBe(true)
    expect(lines[2].some(t => t.text === '"ok"' && t.kind === 'string')).toBe(true)
  })
})
