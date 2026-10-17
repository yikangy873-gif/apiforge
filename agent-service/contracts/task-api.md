> 2026-10-16 最新：工作台固定由服务端写入 `context.generationMode=query-plan.v1`，模型返回封闭查询计划，程序编译现有公共 proposal；无自由 SQL/Groovy 回退。详见 [查询计划合同](../../docs/设计/2026-10-16-SQL查询计划合同.md)。单入口生成/手动应用边界不变，discuss 与旧公共调用方保留兼容。

同日新增受限 2–3 表 INNER JOIN 计划；顶层平面对象示例可保留最终单对象。调用方可声明布尔 `context.supportsSingleObjectResponse`，true 时必须同时支持 Groovy 转换。编译器才会使用 `rows.singleOrNull()`：0条null、1条对象、多条固定错误。公共 `responseContract.shape=array` 仅表示脚本输入，不表示最终响应一定为数组。缺字段/不支持形状等可确定问题通过同一授权、校验、截止时间与终结路径返回 `needs_clarification`，无须调用模型。

> 2026-10-16 扩展：脚本模式新增受限 Groovy 响应转换，见 [完整合同](../../docs/设计/2026-10-16-Groovy响应转换合同.md)。该扩展取代下文一期中“不支持响应外壳/仅五字段”的限制；其余身份、只读 SQL、显式应用边界不变。

# SQL Agent 调用合同 v1

## 单入口生成与模型编码（2026-10-16 后续调整）

工作台统一使用生成入口，有歧义才通过 needs_clarification 追问。discuss/discussed 仍为兼容合同，不再要求用户先讨论再确认生成。

模型专属 Schema 由 `SqlModelOutput.schema()` 派生：仅将 `responseContract.envelope` 改为原生 `{version:"groovy-response.v1",script:"..."}` 或 null，避免模型生成双重 JSON 字符串。服务端先严格检查模型结构，再用 JSON 序列化器无损编码回公共 `envelope.json`，然后执行原有 SQL/参数/示例/Groovy 校验。公共 Schema、工作台补丁和应用门禁不变；未知字段不通过转换丢弃。

只兼容剥离完整单层 JSON 代码围栏，不截取混合文本或修补 JSON 内容；剥离后仍执行严格解析。格式失败仅记录固定类别和数字行列位置，不记录模型原文或解析异常 cause；有限修复在局部内存中携带有界失败正文与安全原因，正文不写任务存储/日志，解析成功即从修复提示中移除。保持最多三次总调用、一次格式修复及原有总时限。网络/拒绝/截断不当作 JSON 格式错误重试。

## 讨论与显式生成扩展（2026-10-16）

`context.interactionMode` 可选为 `discuss` 或 `generate`，省略保持原有生成语义。讨论使用独立闭合 Schema，仅返回 `{"status":"discussed","message":"自然语言说明或问题"}`，message 非空且最多 16 KiB UTF-8；无 proposal/questions。公共任务终态为 discussed，validation 为 `{staticChecksPassed:false,runtimeVerified:false,scope:"discussion-only"}`。讨论不能应用，不能作为 previousTaskId 澄清续轮；后续生成由接入系统创建新的 generate 任务。

`context.conversationHistory` 可选，为已认证接入系统构造的 `{role:"user"|"assistant",content:string}` 数组，最多 40 条、整个数组 32 KiB UTF-8，单条非空且最多 16 KiB，允许 LF/CR/Tab、拒绝其他 C0/DEL。历史作为需求数据，不覆盖系统指令、最新需求/示例或真实元数据；助手建议不等于用户确认。保留既有 128 KiB context、144 KiB 请求、三次调用与总时限，超限拒绝且不截断。

每轮 Schema 应从 `AgentCapability.outputSchema(context)` 取得；原无参 Schema 仍表示生成合同。只有 generate 产出的 ready 提案可进入应用校验。讨论失败/取消、幂等与授权核对沿用原任务机制，终态清除公共服务输入快照。工作台续聊字段和服务端历史归属见 workbench-adapter.md；公共顶层不接受 conversationTaskId。

## 对话扩展（2026-10-15）

`context.examples` 可包含 `requestJson`、`responseJson` JSON 原文字符串，各最多 16 KiB UTF-8、16 层，严格拒绝重复键／尾随 JSON／危险路径键并保持数值精度；请求是对象，响应是对象或非空同形对象数组，首版不支持数组参数和嵌套响应字段。缺失表示未提供，不允许 null／空串。

`context.previousProposal` 是已认证业务后端冻结的一层 `{requirements, assumptions, proposal}`，用于生成后修改；拒绝额外嵌套历史。示例、旧提案、用户文字与表注释均作为数据，不授予新工具权限。业务后端负责旧任务归属、ready、校验与 sourceRevision 核对。公共顶层不新增 refineTaskId；已有 previousTaskId 仍只允许回答 needs_clarification，输出 sql.generate.v1 不变。

新输入需先升级公共服务再升级接入方。旧请求兼容；原 128 KiB context、144 KiB request、调度／超时／重试上限不变。默认隐藏结构只是工作台显示策略，不改变受控模型上下文。

对象示例改为列表须明确确认。专用追问 ID 为 `response_shape_array`，问题文字为“响应示例是单个对象。是否允许返回所有匹配行？请选择‘返回列表’，或选择‘保留对象’并说明单行选择规则。”（实现采用中文双引号）；回答 `返回列表` 或 `confirm_array` 才授权改为列表。普通其他问题仍支持自由回答。公共服务将已校验 questionId 的问题／回答作为有界内部证据保留在续轮中，不改变冻结 contextDigest，也不向浏览器暴露完整历史。

生成后修改时，接入后端仅在旧结果 ready／静态校验通过、旧输出 shape 为 `array` 或 `rows`、当前与旧 responseJson 原文完全一致且为对象示例时，增加服务端拥有的 `context.confirmedResponseShape`。公共服务同时核对 previousProposal 的形态。该字段不属于浏览器创建合同；修改示例后不继承确认。

本合同对应当前公共服务实现：Agent 为 `sql-interface`，能力版本为 `sql.generate.v1`，产物类型为 `sql-interface-proposal`。第一阶段只注册 SQL Agent，Vue Agent 尚不可调用。公共服务生成草稿并做静态校验，不连接业务数据库，也不执行、保存或发布 SQL 接口。

机器可读入口为 [openapi.yaml](./openapi.yaml)。[sql-generate-v1.schema.json](./sql-generate-v1.schema.json) 由 Java 的 `SqlProposalValidator.outputSchema()` 直接导出，是公共提案结果的结构合同；它不包含服务器附加的任务状态、验证结论或身份信息。管理接口另见 [admin-api.md](./admin-api.md)。

## 身份和调用范围

接入业务后端使用管理员签发的 `Authorization: Bearer <clientId.secret>`。凭据只由后端保存，不交给浏览器。`tenantId`、`actorId` 和 `resourceRef` 是经过业务后端认证后声明的范围；公共服务核对 client 的租户、Agent 和模型授权，业务后端仍负责终端用户权限。

创建任务时，范围放在 JSON 请求中。读取和取消时，必须同时提供以下三个请求头，且与创建任务的值逐项相同：

| 请求头 | 内容 |
| --- | --- |
| `X-Agent-Tenant` | `tenantId` |
| `X-Agent-Actor` | `actorId` |
| `X-Agent-Resource` | `resourceRef` |

任务 ID 本身不是授权。跨 client、租户、操作者、资源或 Agent 不能读取、取消或续轮其他任务。名称和身份类字符串需非空，任务范围字段最多 128 个字符，不允许控制字符。读取/取消不需要 `Idempotency-Key`。

## 创建任务

`POST /v1/agents/sql-interface/tasks`，JSON 请求，成功返回 HTTP `202` 和完整任务对象。

必须发送 `Idempotency-Key`：8 至 128 位，只允许 `A-Z a-z 0-9 . _ : -`。完整示例见 [create-task.json](./examples/create-task.json)。

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `capability` | 是 | 固定 `sql.generate.v1` |
| `tenantId`、`actorId`、`resourceRef` | 是 | 当前已认证业务调用范围 |
| `sourceRevision` | 是 | 调用方提供的草稿版本/快照标识；最多 128 字符 |
| `context` | 是 | 本次已选真实结构及需求，见下文 |
| `modelProfileId` | 否 | 必须在该 client 获授权的模型中；缺省取当前 client、tenant、Agent 的设置 |
| `contextDigest` | 否 | 必须与服务端重算值一致；初次接入建议省略 |
| `previousTaskId` | 否 | 需要继续回答的 `needs_clarification` 任务 |
| `answers` | 续轮时 | `{questionId,value}` 数组，完整回答上一轮全部问题 |

创建请求拒绝未知顶层字段。请求序列化后不能超过 144 KiB；HTTP 入口另有 192 KiB 原始 JSON 字节限制。首轮不要发送 `answers`。可选字段不使用时应省略，不能用 `null` 代替要求非空字符串的字段。

context 包含：

- `dialect: "postgresql"`。
- `tables`：1 至 20 张表，每项包含 `schema`、`name`、非空 `columns` 和 `foreignKeys` 数组。列包含 `name`、`type`、`nullable`、`primaryKey`、`unique`，后三项必须为布尔值。所有表合计最多 2000 列。
- `relations`：最多 100 项的关系描述数组。
- `requirements`：`businessLogic` 字符串以及 `inputs`、`outputs` 数组。业务描述最多 16 KiB UTF-8，输入、输出摘要各最多 100 项。
- 可选 `currentSql`：不超过 100000 字符的当前草稿 SQL，或 `null`。
- 可选 `runtimeContract`：当前只支持省略、`null` 或 `{}`；非空扩展合同会被拒绝，不能借此声明任意运行时能力。

context 的总序列化 UTF-8 大小最多 128 KiB。结构必须由接入后端按真实权限读取，不应信任浏览器自报列结构。表名/列名是数据库元数据中的实际名称，不预先加 SQL 引号。列的 `unique: true` 专指**单列唯一约束**，不能表示“属于某个联合唯一键”；联合主键的单个成员不会被当作唯一列。

`relations`、`foreignKeys` 及需求数组中的说明是有界上下文数据，第一阶段没有把它们声明为完整的关系约束证明。表注释、列注释、现有 SQL 和需求中的文字没有改变系统提示词或工具权限的权力。不要发送业务行样本、数据库密码、连接串、模型密钥或会话 Cookie。

`contextDigest` 为规范化 context 的 SHA-256 小写十六进制摘要：递归按对象键排序，保持数组顺序，再对紧凑 JSON 的 UTF-8 字节计算摘要。跨语言数字序列化可能不同，省略该字段可避免自行实现不一致；服务端响应仍返回重算结果。`sourceRevision` 由调用方维护，公共服务不会读取业务系统来确认它是否仍然最新。

## 幂等、轮询和续轮

幂等作用域是 `clientId + tenantId + actorId + agentId + resourceRef`。在 24 小时保护期内，同一作用域和同一键：

- 相同规范化请求返回原任务的当前状态，不重复调用模型；HTTP 状态仍为 `202`。
- 不同请求返回 `409 IDEMPOTENCY_CONFLICT`。可选字段是否出现也属于请求内容；不要在重试中添加 `modelProfileId`、`contextDigest` 或更改草稿版本。
- 结果已过期或被清理时返回 `410 TASK_EXPIRED`，不会悄悄重发模型请求。用户明确发起新任务时应使用新键。

同一完整资源范围最多有一个活动任务；不同键重复提交会返回 `409 RESOURCE_BUSY`。`needs_clarification` 属于已结束的当前轮次，不占运行工作线程。

使用 `GET /v1/agents/sql-interface/tasks/{id}` 轮询，并携带 Bearer 凭据和三个范围请求头。建议每秒一次；关闭前端面板停止轮询，不自动取消任务。完成任务保留 30 分钟，之后直接读取可能返回 `410 TASK_EXPIRED`；后台清理完成后返回 `404 NOT_FOUND`。幂等墓碑保留时间更长，所以原创建请求重放仍可明确返回 `410`。

| 状态 | 含义 |
| --- | --- |
| `queued` | 等待有界调度 |
| `preparing_context` | 任务已认领，准备本轮数据 |
| `understanding`、`generating`、`validating` | 本轮处理中 |
| `needs_clarification` | 本轮已完成，结果包含问题、`proposal: null` |
| `ready` | 结果可预览，结构和已支持范围的静态检查已通过 |
| `failed` | 模型/服务失败，或最多两次修复后仍未通过校验 |
| `cancelled` | 主动取消或授权/配置变化终止 |
| `timed_out` | 模型超时或总时限到期 |
| `interrupted` | 服务关闭或重启导致中断；不自动重发 |

任务响应包含 `agentId`、`contractVersion`、`artifactType`、`modelProfileId`、`modelVersion`、`contextDigest`、`sourceRevision`、时间戳、状态和错误字段。输入 context、答案及内部授权版本不在响应中返回。任务示例见 [task-queued.json](./examples/task-queued.json) 和 [task-ready.json](./examples/task-ready.json)。

续轮重新创建任务，并发送新的幂等键、`previousTaskId` 和 `answers`，见 [continue-task.json](./examples/continue-task.json)。上一轮必须属于同一完整范围、仍在保留期内且为 `needs_clarification`。context 摘要及 `sourceRevision` 必须保持一致，回答通过 `answers` 传入；context 或草稿版本变化时应创建独立首轮。每个问题必须回答一次，不能缺失、重复或引用未知问题；最多 20 条，每个 `value` 最多 8000 字符、非空且无控制字符。最多允许五次澄清续轮，之后需整理需求重新发起。

服务端保留已核验的问题与答案配对，用于本链路后续澄清；这些内部记录不出现在任务响应中。排队前，完整任务快照加上 64 KiB 模型结果与 8 KiB 状态元数据预留必须不超过单记录 512 KiB。超限返回 `413 CLARIFICATION_HISTORY_LIMIT`，不创建任务或幂等记录、不调用模型、不截断历史；可缩短回答后以被拒绝的键重试，或整理需求创建独立首轮。

## 模型输出和应用边界

生成阶段模型只允许返回 `status`、`questions`、`requirements`、`assumptions`、`proposal`；所有结构化对象禁止额外属性。每个 Schema 属性都是必填项，允许缺省语义的字段通过 `null` 表达。讨论阶段使用上文独立小型 Schema，不要求生成配置。

- `needs_clarification` 必须有非空问题数组，问题 `id` 唯一且非空，问题文本非空，`proposal` 必须为 `null`。见 [clarification-output.json](./examples/clarification-output.json)。
- `proposed` 必须没有待回答问题，并包含完整提案。见 [proposed-output.json](./examples/proposed-output.json)。
- 输出 `requirements` 固定为 `businessLogic` 字符串和 `relations`、`inputs`、`outputs` 三个字符串数组；它与输入 context 的较宽上下文结构不同。
- `proposal` 仅含 `sql`、`parameters`、`requestExample`、`responseContract`、`outputFields`、`usedTables`、`changeSummary`。不能修改接口路径、请求方法、数据源、超时、返回行数上限或发布状态。

为使模型 JSON Schema 的每个对象都保持闭合，任意键请求示例采用固定包装：

```json
{"requestExample":{"json":"{\"data\":{\"id\":42}}"}}
```

`json` 的内容必须再次解析成一个 JSON **对象**，而不是数组或字符串；最多 16 KiB UTF-8、最多 16 层嵌套，不允许尾随第二个 JSON 值、重复键或 `__proto__` / `prototype` / `constructor` 键。`responseContract.envelope` 的结构同样预留 `{json:string}`，但第一阶段只能为 `null`；非空外壳会被明确阻断。

每个参数包含 `name`、`valueType`、`required`、`nullable`、`requestPath`、`itemType`、`defaultValue`。`name` 使用字母或下划线开头、后续字母/数字/下划线，最多 64 字符；SQL 只使用 `:name` 命名参数，禁止 `?` 位置参数。SQL 中使用的参数集合与配置必须完全一致。`requestPath` 为安全的点分对象路径，例如 `data.id`，最多 512 字符、16 段；不支持数组下标。

| `valueType` | 当前标量请求示例/默认值规则 |
| --- | --- |
| `string` | JSON 字符串 |
| `integer` | JSON 整数 |
| `number` | JSON 数字 |
| `boolean` | JSON 布尔值 |
| `date` | ISO 日期字符串，例如 `2026-10-15` |
| `datetime` | 含 UTC 偏移的 ISO 日期时间，例如 `2026-10-15T08:00:00Z` |
| `uuid` | 标准带连字符 UUID 字符串 |
| `array` | Schema 为后续扩展预留；当前参数绑定校验明确拒绝 |

标量的 `itemType` 必须为 `null`。`defaultValue: null` 表示没有非空默认值。示例必须提供必填路径，除非存在类型正确的非空默认值；显式 `null` 只有在 `nullable: true` 时有效。不能用字符串 `"42"` 代替整数 `42`。参数说明不能替代消费方对真实参数绑定器的校验。

`responseContract.shape` 只能为 `object`、`array` 或 `rows`。`fields` 逐项包含 `name` 和 `valueType`；字段名和 `outputFields` 必须按 SQL 实际输出顺序完全一致。`valueType` 使用相同枚举，但静态校验**没有推断 PostgreSQL 的真实结果类型**；不得把枚举合法当成数据库类型已经得到证明。`usedTables` 必须精确列出实际引用的已选基础表，不含 CTE 名。

`object` 必须能证明最多一行：当前支持 `LIMIT 0/1`、无分组标量聚合、无 FROM 的单行 SELECT、已证明单行的派生来源，或单表唯一列/单列主键的等值查找。联合主键单字段、包含 JOIN 的主表唯一过滤都不能单独证明返回一行。不得为了消除业务歧义擅自增加 `LIMIT 1`。

`ready` 的验证字段由服务器生成：

```json
{"staticChecksPassed":true,"runtimeVerified":false,"scope":"selected-schema-snapshot"}
```

`needs_clarification` 也可能带该字段，此时只表示追问结果符合合同，没有已验证的 SQL。公共服务不会接受模型自报的验证结果。应用前，业务系统仍须检查当前权限、选表结构、源版本、编辑状态、真实绑定规则和响应映射，随后沿用原有真实测试、保存和发布流程。

## 静态 SQL 范围

支持单条只读 SELECT、顺序定义的非递归只读 CTE、真实表/列及别名、普通双引号大小写标识符、非相关 FROM/IN/EXISTS 子查询、可证明单行的标量子查询、显式 ON JOIN、交叉/逗号连接、显式输出列、普通 DISTINCT、过滤、按真实列 GROUP BY、HAVING、按列/输出别名排序，以及非负整数或命名参数 LIMIT/OFFSET。

允许的内建函数为 `count`、`sum`、`avg`、`min`、`max`、`lower`、`upper`、`length`、`abs`、`round`、`coalesce`、`nullif`，可限定 `pg_catalog`。未知函数、其他函数 schema 和未支持表达式返回阻断诊断。

以下语法不会被误报通过：CTE 内写入、INSERT/UPDATE/DELETE/DDL、SELECT INTO、行锁、递归 CTE、相关子查询、UNION 等集合操作、窗口函数、LATERAL/表函数、GROUPING SETS、方言扩展、按位置序号排序和输出星号。只有 `COUNT(*)` 支持星号。解析器不能可靠保留带点的双引号标识符（例如 `"x.y"`），因此返回 `UNVERIFIED_IDENTIFIER`，不把它误称为 PostgreSQL 非法语法。

任何非空诊断列表都阻断产物通过，包括 `UNVERIFIED_*`。服务最多进行两次有界修复；仍失败时任务为 `failed`、`errorCode: VALIDATION_FAILED` 并带 `diagnostics`。不支持的查询仍应由业务方手动处理或缩小到已验证范围，不能绕过结果校验直接应用。

静态成功不证明数据库实时权限、结构未变化、函数重载/自定义类型或运算符解析、实际输出类型、性能、业务关系正确性或一对多重复结果风险；本服务从未执行这条 SQL。

## 取消、限额和错误

`POST /v1/agents/sql-interface/tasks/{id}/cancel` 不发送请求体，成功返回 `204`。运行中任务和待澄清任务变为 `cancelled`；已经 ready/failed 等终态的任务保持原状态。重复取消不重发模型请求。系统会尽力中断上游连接并丢弃迟到结果，但不能承诺供应商已经停止计算或计费。

| 限制 | 当前值 |
| --- | --- |
| 总任务时限（含排队、模型调用、修复） | 120 秒 |
| 单次模型调用 | 连接配置 5–45 秒，且受剩余总预算约束 |
| 生成尝试 | 最多 3 次，即最多 2 次静态修复 |
| 同时上游请求 | 全局 2，同模型连接 1；管理测试共享配额 |
| client 执行配额 | 配置为 1–2；同 client、tenant 同时运行最多 1 个 |
| 每 client 活动任务（排队和运行合计） | 最多 3 个 |
| 全局等待队列 | 最多 8 个 |
| 同完整资源范围活动任务 | 最多 1 个 |
| 保留中的任务 | 最多 100 个，并受 32 MiB 任务载荷限制 |
| 幂等墓碑 | 全局最多 10000，每 client 最多 1000，保留 24 小时 |
| 模型输出 | 最多 64 KiB UTF-8 |
| SQL 字符数 | 最多 100000，还同时服从上下文/输出字节上限 |
| SQL 预检/分析复杂度 | 4000 词元/节点，48 层嵌套 |
| SQL 解析/分析时间 | 解析器 1000 ms，包含解析的分析截止预算 2000 ms |

错误响应固定为 `{code,message,requestId}`，另有 `X-Request-ID` 响应头；不返回内部堆栈或敏感模型原始响应。

| HTTP | 常见情况 |
| --- | --- |
| `400` | JSON/字段/上下文/合同/答案无效，或提供的 contextDigest 不一致 |
| `401` | 缺少、停用、撤销或无效的服务凭据 |
| `403` | 租户、Agent、模型未授权，或当前范围未启用 Agent |
| `404` | 任务不存在/不属于当前范围、引用记录不存在，或 Agent 未注册 |
| `409` | 幂等冲突、资源忙、配置/授权版本变化、模型未启用或未完成能力测试 |
| `410` | 任务过期；原幂等请求不会自动重发 |
| `413` | 原始 JSON 或存储载荷超过入口上限 |
| `429` | 有界队列、任务、幂等记录或模型并发已满 |
| `500` | 已脱敏的内部错误 |

超过逻辑 context/请求/模型合同上限也可能以 `400` 或任务失败返回，不能仅按 `413` 判断所有资源限制。模型超时通常通过任务 `timed_out` 状态体现，不是创建接口等待后返回一个同步超时。服务采用单实例调度；重启会将遗留活动任务标为 `interrupted`，保留幂等保护且不自动重复付费调用。

## 示例文件说明

`examples/` 中的 UUID、租户、actor、模型和时间均为合成示例。创建任务前须由管理员实际建立连接、完成测试、签发 client 凭据、授权租户/模型并启用范围设置。创建示例故意省略 `modelProfileId`，由实际默认设置选择；不要把示例 UUID 当成存在的服务资源。

导出 Schema 时应调用当前编译版本的 `SqlProposalValidator.outputSchema()`，不要手写镜像结构。发布合同前将模型示例用该 Schema 检查，并调用 `SqlProposalValidator.validate(context, output)`；只有 Schema 验证无法覆盖 SQL、状态关系、请求示例内容、参数及基数约束。
