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

export function getGroovySpecMarkdown(executionOnly?: boolean): string {
  const modeText = executionOnly ? '业务脚本（仅 Groovy 模式）' : '响应转换脚本（SQL + Groovy 模式）'
  return `# GROOVY 脚本规范（受限执行环境）

> 当前模式：**${modeText}**。本规范定义了平台内 Groovy 脚本的执行环境、输入变量、返回协议、受限 API 清单、常用示例与安全限制，便于根据规范进行脚本开发。

---

## 1. 编辑与输出说明

### 输入变量
- \`request\`：HTTP 请求上下文对象，包含：
  - \`request.body\`：请求 Body（POST / PUT / DELETE 为 JSON Map）
  - \`request.query\`：URL Query 参数（GET 请求时包含查询键值）
  - \`request.headers\`：请求头信息
- \`params\`：接口定义所提取并校验的请求参数映射表
${executionOnly ? '' : `- \`rows\`：SQL 最后一次查询返回的结果集对象列表（\`List<Map<String, Object>>\`）。
  - **重要**：键名严格对应 SQL 输出列别名且区分大小写；PostgreSQL 驼峰别名必须用双引号包裹，如 \`SELECT staff_name AS "staffName"\`。`}

### 返回内容协议
- 脚本 \`return\` 的结果即为最终返回给调用方的完整 HTTP JSON 响应（支持对象 \`Map\`、数组 \`List\` 或 \`null\`）。
- **平台不会自动包裹外壳**（不会自动添加 \`code\` / \`data\` / \`info\`），如需包装结构需在脚本中自行返回，例如 \`return [code: 200, message: "成功", data: result]\`。
${executionOnly ? '' : '- 默认单条查询推荐使用 \`rows.singleOrNull()\`：0 条记录返回 \`null\`，1 条返回对象，多条将直接报错（需收紧 WHERE 条件或改用数组返回）。'}

### 字段来源与数据保真
- 按业务需要从请求（\`request\` / \`params\`）、SQL 结果（\`rows\`）或外部接口读取并组装，平台不补造业务数据。

### 保存与发布约束
- 手工修改脚本仅改变当前界面草稿；修改脚本会使原测试证明失效。
- 须在「测试工作台」显式测试验证通过后，方可按既有流程保存草稿并发布版本。

---

## 2. 业务脚本结构与受限 API（仅 Groovy 模式）

在「仅 Groovy」模式下，脚本结构为一个包含 \`invoke(Map params, String currentEnv)\` 入口方法的类：

\`\`\`groovy
import com.iwhalecloud.bassc.lcdp.orchestration.engine.util.OrchestrationContextUtil
import groovy.json.JsonGenerator
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import javax.sql.DataSource
import java.sql.Timestamp
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

class Handler {
    def invoke(Map params, String currentEnv) {
        // params 为完整请求数据（POST/PUT 读 Body，GET 读 Query）
        def phone = params.data?.phone ?: params.phone

        // 在此编写业务逻辑、辅助方法、数据库查询或外部接口调用
        return [code: 200, message: "成功", data: [phone: phone, env: currentEnv]]
    }
}
\`\`\`

### 允许导入的受限 API 清单
- \`com.iwhalecloud.bassc.lcdp.orchestration.engine.util.OrchestrationContextUtil\`
- \`groovy.json.JsonGenerator\`
- \`org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate\`
- \`org.springframework.jdbc.datasource.DataSourceTransactionManager\`
- \`org.springframework.transaction.TransactionDefinition\`
- \`org.springframework.transaction.support.TransactionTemplate\`
- \`javax.sql.DataSource\`
- \`java.sql.Timestamp\`
- \`java.time.LocalDateTime\`
- \`java.time.format.DateTimeFormatter\`
- \`java.time.format.ResolverStyle\`

### JDBC 与事务支持
- \`OrchestrationContextUtil.getContext().getDataSource('default')\`：获取当前接口绑定的默认数据源。
- \`currentEnv\`：默认为 \`local\`。
- JDBC 支持操作：\`queryForList\`、\`update\`、\`batchUpdate\`。
- 事务支持模式：\`REQUIRED\`、顺序 \`REQUIRES_NEW\`、\`READ_COMMITTED\`。
- **回滚机制**：测试工作台与历史试跑时自动回滚数据库写入；序列自增与外部 HTTP 调用无法回滚。

---

## 3. 常用脚本示例

### 示例 1：纯 HTTP 外部调用（请求组装）
\`\`\`groovy
def payload = [orderId: request.body?.orderId, source: 'lingye']
def res = http.request([method: 'POST', url: 'https://api.example.com/orders', body: payload])
return [code: res.status, data: res.body]
\`\`\`

### 示例 2：单对象或 null（默认 rows.singleOrNull）
\`\`\`groovy
return rows.singleOrNull()
\`\`\`

### 示例 3：原始结果集列表
\`\`\`groovy
return rows
\`\`\`

### 示例 4：单对象投影与空安全
\`\`\`groovy
def row = rows.singleOrNull()
return row == null ? null : [staffName: row['staffName'], staffId: row['staffId']]
\`\`\`

### 示例 5：列表字段投影（collect）
\`\`\`groovy
return rows.collect { [staffName: it['staffName'], staffId: it['staffId']] }
\`\`\`

### 示例 6：自定义响应外壳封装
\`\`\`groovy
return [code: 200, data: rows]
\`\`\`

### 示例 7：外部 HTTP 与 SQL 结果拼接
\`\`\`groovy
def extRes = http.request([method: 'GET', url: 'https://api.example.com/extra'])
return [code: 200, external: extRes.body, localData: rows]
\`\`\`

---

## 4. 语法支持与安全限制

### ✓ 明确支持的语法
- **基础语法**：\`def\`、\`return\`、\`if / else\` 条件分支
- **数据结构**：Map / List 字面量、下标访问 \`[]\`、安全导航 \`?.\`
- **表达式**：三元运算符 \`? :\`、Elvis 操作符 \`?:\`、标量比较、布尔运算、\`null\` 判空
- **List 集合操作**：\`groupBy\`、\`collect\`、\`findAll\`、\`unique\`
- **Map 集合操作**：\`collect\`（双参数键值遍历）、\`values\`、\`get\`
- **集合通用方法**：\`size()\`、\`isEmpty()\`
- **行对象转换**：\`rows.singleOrNull()\`（无参数）

### ✕ 禁用特性与安全边界
- 不开放任意 Java API、反射（\`Class.forName\`）、本地文件系统（\`File\`）、系统执行（\`Runtime\` / \`Process\`）或自定义类加载。
- 外部网络访问仅允许通过受控 \`http.request\` 调用，受域名白名单及测试显式授权限制。
- 业务脚本不支持继承（\`extends\`）、自定义构造器、方法重载、默认参数、多维数组或嵌套 \`REQUIRES_NEW\`。
- 脚本执行受总超时、执行步数、递归深度及数据体积限制；平台抛出的安全配额异常不能通过业务 \`try-catch\` 忽略。

---

## 5. 配额与运行预算

| 维度 | 轻量响应脚本 (SQL + Groovy) | 业务脚本 (仅 Groovy) |
| :--- | :--- | :--- |
| **脚本源码大小** | ≤ 16 KiB | ≤ 64 KiB (65,536 字符) |
| **AST 静态节点** | ≤ 4,000 | - |
| **执行操作步数** | ≤ 200,000 步 | ≤ 200,000 步 |
| **执行超时限制** | ≤ 500 ms | 遵守接口总超时配置 |
| **集合/输入行数** | ≤ 10,000 行 | ≤ 10,000 项集合 |
| **输入与输出体积** | 输入与输出各 ≤ 256 KiB | ≤ 1 MiB 数据 |
| **JSON 层级** | ≤ 16 层 | ≤ 16 层 |
`
}
