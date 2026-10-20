/**
 * Groovy 响应转换脚本规范与默认配置
 */

export const DEFAULT_GROOVY_RESPONSE_SCRIPT = 'return rows.singleOrNull()'

export interface GroovyExample {
  id: string
  title: string
  description: string
  code: string
}

export const GROOVY_EXAMPLES: GroovyExample[] = [
  {
    id: 'single-or-null',
    title: '单对象或 null（默认）',
    description: '0 条记录返回 null，1 条返回对象，多条直接报错（需收紧 WHERE 条件或改用数组）',
    code: 'return rows.singleOrNull()',
  },
  {
    id: 'raw-rows',
    title: '原始列表',
    description: '直接返回 SQL 查询的所有结果行对象数组（无数据为 []）',
    code: 'return rows',
  },
  {
    id: 'single-row-projection',
    title: '单对象投影与空安全',
    description: '安全获取单条记录并提取指定字段为 Map，无记录返回 null',
    code: "def row = rows.singleOrNull(); return row == null ? null : [staffName: row['staffName'], staffId: row['staffId']]",
  },
  {
    id: 'list-projection',
    title: '列表字段投影',
    description: '遍历结果集数组映射指定字段列表',
    code: "return rows.collect { [staffName: it['staffName'], staffId: it['staffId']] }",
  },
  {
    id: 'custom-envelope',
    title: '自定义响应外壳',
    description: '包装包含业务状态码与数据体的 HTTP 响应对象',
    code: 'return [code: 200, data: rows]',
  },
  {
    id: 'http-request-pure',
    title: '纯 HTTP 调用（请求组装）',
    description: '请求前从 request/params 组装 body 后调用 http.request，无须绑定 SQL 数据源',
    code: "def payload = [orderId: request.body?.orderId, source: 'lingye']\ndef res = http.request([method: 'POST', url: 'https://api.example.com/orders', body: payload])\nreturn [code: res.status, data: res.body]",
  },
  {
    id: 'http-request-sql',
    title: '外部 HTTP 与 SQL 结果拼接',
    description: '先调用 http.request 再把外部响应与数据库查询结果（rows）拼接返回',
    code: "def extRes = http.request([method: 'GET', url: 'https://api.example.com/extra'])\nreturn [code: 200, external: extRes.body, localData:rows]",
  },
]

export function scriptRequiresExternalCalls(script: string | null | undefined): boolean {
  if (!script || typeof script !== 'string') return false
  return /\bhttp\s*\.\s*request\b/.test(script)
}
