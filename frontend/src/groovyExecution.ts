import type { EndpointInput } from './types'
import { DEFAULT_GROOVY_RESPONSE_SCRIPT } from './scriptResponse'

export const groovyEntryTemplate = `class Handler {
    def invoke(Map params, String currentEnv) {
        // 接收参数：POST / PUT / DELETE 为请求 Body，GET 为 Query
        def phone = params.data?.phone ?: params.phone

        // 在这里编写业务逻辑

        // 返回结果：return 的 Map 就是 JSON 响应
        return [code: 200, message: '成功', data: [phone: phone]]
    }
}`

export const groovyGuideTemplate = `// 需要查询数据库时，取消下面三行 import 的注释，并在上方绑定数据源（见 ③-1）
// import com.iwhalecloud.bassc.lcdp.orchestration.engine.util.OrchestrationContextUtil
// import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
// import javax.sql.DataSource

class Handler {
    // 入口固定为 invoke(Map params, String currentEnv)；每次请求新建实例，字段不跨请求共享
    def invoke(Map params, String currentEnv) {
        // ① 接收参数：params 是完整请求，不是 SQL 查询结果
        //    POST / PUT / DELETE 读 JSON Body，如 {"data":{"phone":"13800138000"}} → params.data.phone
        //    GET 读 Query，如 ?phone=13800138000 → params.phone
        //    currentEnv 为服务器环境标识（LINGYE_GROOVY_CURRENT_ENV，缺省 local）
        Map data = params.data instanceof Map ? params.data : params
        String phone = text(data.phone)

        // ② 校验参数：抛出 IllegalArgumentException 时返回 HTTP 400 和这句提示，本次事务全部回滚
        if (phone.isEmpty()) {
            throw new IllegalArgumentException('phone 不能为空')
        }

        // ③ 业务处理：在这里编写自己的逻辑，可拆分辅助方法、查询数据库或调用外部接口
        Map result = [phone: phone, env: currentEnv]

        // ③-1 查询数据库：每次调用一条 SQL，参数用 :名称 绑定，不要拼接字符串
        // DataSource source = OrchestrationContextUtil.getContext().getDataSource('default')
        // NamedParameterJdbcTemplate jdbc = new NamedParameterJdbcTemplate(source)
        // List<Map<String, Object>> rows = jdbc.queryForList(
        //         'SELECT staff_name AS "staffName" FROM bfm_staff WHERE phone = :phone', [phone: phone])
        // result.put('staffName', rows.isEmpty() ? null : rows.get(0).get('staffName'))

        // ③-2 调用外部接口：地址须在白名单内；测试时需勾选允许外部调用，外呼不能回滚
        // Map res = http.request([method: 'POST', url: 'https://api.example.com/check', body: [phone: phone]])
        // result.put('external', res.body)

        // ④ 返回结果：return 的 Map 就是完整 JSON 响应，HTTP 状态码取接口配置的成功状态码
        return [code: 200, message: '成功', data: result]
    }

    // 辅助方法：把重复逻辑拆出来；不支持方法重载、默认参数和自定义构造器
    private String text(Object value) {
        return value == null ? '' : value.toString().trim()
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
  }
  switch(input: EndpointInput, onlyGroovy: boolean, savedScript?: string | null) {
    if (onlyGroovy === this.onlyGroovy) return
    if (onlyGroovy) {
      this.previous = { sql: input.sql, datasourceId: input.datasourceId, selectedTables: input.selectedTables }
      input.sql = ''
      input.selectedTables = []
      const isSavedUnchanged = savedScript !== undefined && !!input.responseScript?.trim() && input.responseScript === (savedScript ?? '')
      if (isStarterScript(input.responseScript) && !isSavedUnchanged) {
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
