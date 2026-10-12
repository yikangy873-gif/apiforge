import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { createStore, type Kv } from '../api/localStore'
import { parseExample } from '../json/params'
import { analyzeScript, previewOutputColumns, scriptParams, splitSql } from './analyze'
import { WITH_SAMPLE_SQL } from './withSample'

function memory(): Kv {
  const data = new Map<string, string>()
  return {
    getItem(key) {
      return data.has(key) ? data.get(key)! : null
    },
    setItem(key, value) {
      data.set(key, value)
    },
    removeItem(key) {
      data.delete(key)
    },
  }
}

describe('拆句', () => {
  it('字符串和注释里的分号不切开', () => {
    const text = "SELECT 'a;b' AS v FROM t; -- comment ;\nSELECT 2 /* semi; */ FROM u WHERE id = 1"
    const parts = splitSql(text)
    expect(parts).toHaveLength(2)
    expect(parts[0]).toContain("'a;b'")
    expect(parts[1]).toContain('SELECT 2')
    expect(splitSql("SELECT 1 FROM t -- ;\nWHERE id = 1")).toHaveLength(1)
    expect(splitSql('SELECT $$ a;b $$ AS v; SELECT 2')).toHaveLength(2)
    expect(splitSql('SELECT "a;b" FROM t')).toHaveLength(1)
  })

  it('无 WHERE 的 UPDATE / DELETE 会被拦住，子查询里的 WHERE 不算', () => {
    const update = analyzeScript('UPDATE orders SET status = :status', { method: 'POST', maxAffectedRows: 1 })
    expect(update.errors.some((item) => item.includes('第 1 句') && item.includes('UPDATE') && item.includes('没有 WHERE'))).toBe(true)
    const del = analyzeScript('DELETE FROM orders', { method: 'POST', maxAffectedRows: 1 })
    expect(del.errors.some((item) => item.includes('DELETE') && item.includes('没有 WHERE'))).toBe(true)
    const nested = analyzeScript('UPDATE t SET a = (SELECT 1 FROM u WHERE u.id = 1)', { method: 'POST', maxAffectedRows: 1 })
    expect(nested.errors.some((item) => item.includes('没有 WHERE'))).toBe(true)
    const ok = analyzeScript('UPDATE orders SET status = :status WHERE id = :id', { method: 'POST', maxAffectedRows: 1 })
    expect(ok.errors.filter((item) => item.includes('WHERE'))).toEqual([])
    expect(ok.statements[0]?.where).toBe('有')
  })
})

describe('JSON 参数', () => {
  it('空 JSON 不生成参数', () => {
    expect(parseExample('').params).toEqual([])
    expect(parseExample(' \n\t ').params).toEqual([])
    expect(parseExample('').error).toBe('')
  })
})

describe('第八节 WITH 样例', () => {
  it('原文只有 staffId、orderId 两个参数，且整段是一句只读', () => {
    const doc = readFileSync(new URL('../../../docs/需求说明书-V1.2.md', import.meta.url), 'utf8')
    const start = doc.indexOf('```sql\n')
    expect(start).toBeGreaterThan(-1)
    const sql = doc.slice(start + '```sql\n'.length, doc.indexOf('```', start + 6))
    expect(WITH_SAMPLE_SQL).toBe(sql)
    expect(sql).toContain(':staffId::numeric')
    expect(splitSql(sql)).toHaveLength(1)
    const view = analyzeScript(sql, { method: 'POST', maxAffectedRows: 1 })
    expect(view.statements).toHaveLength(1)
    expect(view.statements[0]?.readWrite).toBe('读')
    expect(view.statements[0]?.where).toBe('有')
    expect(view.errors).toEqual([])
    expect(scriptParams(sql)).toEqual(['staffId', 'orderId'])
    expect(scriptParams(sql)).not.toContain('numeric')
  })
})

describe('本地存储', () => {
  it('查询结果不带密码，SQL 原文连 ::numeric 一起留下', () => {
    const store = createStore(memory())
    const source = store.createDatasource({
      name: '业务数据库',
      dbType: 'postgresql',
      host: '192.168.1.10',
      port: 5432,
      database: 'demo_db',
      schema: 'business',
      username: 'demo_reader',
      password: 's3cret-value',
      options: '',
    })
    expect(JSON.stringify(store.listDatasources())).not.toContain('s3cret-value')
    expect(JSON.stringify(store.getDatasource(source.id))).not.toContain('s3cret-value')
    expect(source.status).toBe('untested')
    const app = store.createApp({ name: '订单中心', code: 'orders' })
    const endpoint = store.createEndpoint(app.id, {
      name: '人工恢复',
      path: '/recovery',
      method: 'POST',
      datasourceId: null,
      jsonExample: '',
      params: [],
      sql: WITH_SAMPLE_SQL,
      timeoutSec: 5,
      maxReturnRows: 1000,
      maxAffectedRows: 1,
    })
    expect(store.getEndpoint(app.id, endpoint.id).sql).toBe(WITH_SAMPLE_SQL)
    expect(endpoint.sql).toContain(':staffId::numeric')
  })
})


describe('出参预览', () => {
  it('从 RETURNING 识别列名', () => {
    const sql = `UPDATE bm_staff SET name = :n WHERE id = :id RETURNING staff_id, staff_name, state_date`
    expect(previewOutputColumns(sql)).toEqual(['staff_id', 'staff_name', 'state_date'])
  })
  it('无 RETURNING 时从 SELECT 识别', () => {
    expect(previewOutputColumns('SELECT a, b AS bb FROM t')).toEqual(['a', 'bb'])
  })
})

describe('嵌套块注释', () => {
  it('忽略所有嵌套层中的参数和分号，外部参数照常保留', () => {
    const sql = 'SELECT :id AS n /* outer /* inner */ :hidden; */; SELECT :next AS n'
    expect(scriptParams(sql)).toEqual(['id', 'next'])
    expect(splitSql(sql)).toHaveLength(2)
  })
})
