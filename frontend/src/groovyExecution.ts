import type { EndpointInput } from './types'
import { DEFAULT_GROOVY_RESPONSE_SCRIPT } from './scriptResponse'

export const groovyEntryTemplate = `class GroovyExample {
    def invoke(Map params, String currentEnv) {
        // 1. 接收参数：params 是完整请求，不是 SQL 查询结果
        // POST / PUT / DELETE 的 JSON Body 示例：{"data":{"phone":"13800138000"}}
        // GET 的 Query 示例：?phone=13800138000
        def phone = params.data?.phone ?: params.phone

        // 2. 编写业务逻辑：这里可校验参数、查询数据库或调用外部接口
        // 以下仅演示组装返回数据，请替换为自己的业务逻辑
        def result = [phone: phone]

        // 3. 返回参数：return 的 Map 会作为完整 JSON 响应
        // 返回示例：{"code":200,"message":"成功","data":{"phone":"13800138000"}}
        return [code: 200, message: '成功', data: result]
    }
}`

export function requestScript(_method: string) {
  return groovyEntryTemplate
}

function isStarterScript(script?: string) {
  const compact = (script ?? '').replace(/\s/g, '').replace(/;$/, '')
  return ['', DEFAULT_GROOVY_RESPONSE_SCRIPT.replace(/\s/g, ''), 'returnrows',
    'return[code:200,data:rows]', 'return[code:200,data:request.body]',
    'return[code:200,data:request.query]'].includes(compact)
}

// A draft-local UI preference; no new wire-format mode and no cache across endpoints.
export class GroovyExecutionChoice {
  onlyGroovy = false
  private previous: Pick<EndpointInput, 'sql' | 'datasourceId' | 'selectedTables'> | null = null
  private replacedScript: { original: string | undefined; generated: string } | null = null
  load(input?: EndpointInput) {
    this.previous = null
    this.replacedScript = null
    this.onlyGroovy = !!input && input.mode !== 'workflow' && !input.sql.trim() && !!input.responseScript?.trim()
    if (this.onlyGroovy && input && isStarterScript(input.responseScript)) input.responseScript = groovyEntryTemplate
  }
  switch(input: EndpointInput, onlyGroovy: boolean) {
    if (onlyGroovy === this.onlyGroovy) return
    if (onlyGroovy) {
      this.previous = { sql: input.sql, datasourceId: input.datasourceId, selectedTables: input.selectedTables }
      input.sql = ''
      input.selectedTables = []
      if (isStarterScript(input.responseScript)) {
        this.replacedScript = { original: input.responseScript, generated: requestScript(input.method) }
        input.responseScript = this.replacedScript.generated
      }
    } else if (this.previous) {
      Object.assign(input, this.previous)
      if (this.replacedScript && input.responseScript === this.replacedScript.generated) input.responseScript = this.replacedScript.original
      this.replacedScript = null
      this.previous = null
    }
    this.onlyGroovy = onlyGroovy
  }
}
