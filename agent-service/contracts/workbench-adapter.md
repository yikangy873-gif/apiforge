> 2026-10-16 最新：工作台固定由服务端写入 `context.generationMode=query-plan.v1`，模型返回封闭查询计划，程序编译现有公共 proposal；无自由 SQL/Groovy 回退。详见 [查询计划合同](../../docs/设计/2026-10-16-SQL查询计划合同.md)。单入口生成/手动应用边界不变，discuss 与旧公共调用方保留兼容。

同日关联扩展：支持 2–3 张已选表的受限 INNER 等值关联。服务端固定写入 `supportsSingleObjectResponse=true` 并参与 context 冻结摘要；浏览器不得覆盖。顶层平面对象示例保持最终对象：0条null、1条对象、多条明确报错；`shape=array` 仍仅描述 SQL 输入。缺少响应字段对应表时直接澄清补选，不生成部分字段提案。

> 2026-10-16 后续调整：工作台改为单一「生成 SQL」入口，默认直接 generate；必要时澄清，后续修改仍通过同一入口生成。移除先 discuss 再确认生成的 UI 要求，后端 discuss 合同保留兼容。提案仍需用户手动应用，测试/保存/发布保持独立。模型 Groovy 描述符的编码在公共服务内完成，对本适配器仍返回原 envelope.json 合同。

> 2026-10-16 扩展：脚本模式新增受限 Groovy 响应转换，见 [完整合同](../../docs/设计/2026-10-16-Groovy响应转换合同.md)。该扩展取代下文一期中“不支持响应外壳/仅五字段”的限制；其余身份、只读 SQL、显式应用边界不变。

# SQL 工作台本机适配器（第一阶段）

## 讨论、确认生成、手动应用（2026-10-16）

创建 body 兼容增加 `interactionMode?: "discuss"|"generate"`（省略仍按旧客户端生成）和 `conversationTaskId?: string`。conversationTaskId/refineTaskId/previousTaskId 三者互斥。浏览器不能提供 conversationHistory 或自报 assistant 历史。默认发送 discuss；点击「确认并生成」才提交 generate；应用仍单独点击并调用 validate。

discuss 的终态为 `discussed`，`result={status:"discussed",message:string}`；没有提案，staticChecksPassed=false/runtimeVerified=false，前端停止轮询并作为普通助手文本展示，不能显示生成校验通过或调用应用。

conversationTaskId 引用本接口/草稿的 discussed、ready 或 needs_clarification 任务，且草稿、选表、保存版本、数据源版本、实际结构必须与父任务一致；父任务取消、过期或活动中均拒绝。适配器从自身冻结输入和受控任务结果构造有界 conversationHistory；继续 ready 提案时同时保留 previousProposal。上限 40 条/32 KiB、单条 16 KiB，超限明确要求整理需求后新建对话，不截断、不编造用户确认。新需求和最新 JSON 示例优先；更换 responseJson 不继承旧 confirmedResponseShape。

生成澄清续轮只带 previousTaskId/answers，保留原 interactionMode/draft/tables/requirements/relations/examples，不再带 conversationTaskId；历史和旧提案从该任务冻结上下文恢复。适配器另在当前 Prepared 快照累计保存服务端配对的问题原文及用户原回答，不进入冻结 contextDigest；转为普通讨论时完整带入，不能只保留最后一轮回答。幂等未知结果重试复用同模式、同历史、同请求，应用刷新也不重新读取祖先，避免祖先过期后改变有效任务。

confirmedResponseShape 只能从 envelope=null 的已验证平面列表提案继承。Groovy 的 shape=array 仅指 SQL 输入行，不能推导为用户同意将最终对象改为列表。

前端新讨论或输入变更使旧提案不可应用，完成新生成后才解锁；旧产物可保留只读预览。讨论、生成与应用不执行、保存或发布 SQL，不改动流程模式。

用户已选择本机单用户开发，部署前接统一登录。`LINGYE_SQL_AGENT_MODE=local-single-user` 显式启用，默认关闭。

环境：`LINGYE_AGENT_URL`、`LINGYE_AGENT_CREDENTIAL`（仅后端）、`LINGYE_AGENT_TENANT=local`、`LINGYE_AGENT_CONSOLE_URL`、`LINGYE_SQL_AGENT_ORIGINS`（逗号分隔的精确工作台 Origin）。actor 固定 local-developer，resourceRef 绑定应用及已保存接口或临时草稿作用域。仅允许 loopback remoteAddr 和 localhost/127.0.0.1/[::1] Host，不信任转发头；修改请求须 X-SQL-Agent-CSRF，出现的 Origin 必须匹配配置。生产必须替换身份解析器。

- GET `/api/sql/agent/status` → `{enabled,mode,csrfToken?,consoleUrl?,message}`。使用原已保留的 `/api/sql/` 管理子树；不提供 `/api/sql-agent/status` 别名，该旧地址仍可作为正式自定义业务路由。
- POST `/api/apps/{appId}/endpoints/{endpointId}/sql-agent/tasks` → 202 公共任务，用于已保存接口。
- 未保存接口使用 `/api/apps/{appId}/sql-agent/drafts/{draftId}/tasks`，同样提供创建、查询、取消、validate 子路由；draftId 为编辑器会话 UUID，draft.rowVersion=0。SQL 可为空，但必须有手选真实表。生成和应用不创建目录接口，详见 [未保存草稿合同](../../docs/设计/2026-10-15-SQL-Agent未保存草稿合同.md)。
- GET 同路径 `/{taskId}` → 公共任务，附 `contextTables:[{schema,name,columnCount}]`，不返回完整上下文。
- POST 同路径 `/{taskId}/cancel` → 204。
- POST 同路径 `/{taskId}/validate`，body=`{draft,tables}` → `{canApply:true,configPatch:{sql,params,jsonExample,responseShape,responseTemplate},outputFields,validation}`。

创建 body：

```json
{
  "idempotencyKey":"browser-generated-uuid",
  "draft":{"mode":"script","method":"POST","datasourceId":"source-id","rowVersion":1,"sql":"","params":[],"jsonExample":"","responseShape":"rows","responseTemplate":"","responseEncoding":"legacy"},
  "tables":[{"schema":"public","name":"orders"}],
  "requirements":{"businessLogic":"按订单编号查询","inputs":["id 整数必填"],"outputs":["订单编号 id"]},
  "relations":[]
}
```

续轮可带 previousTaskId 和 answers:[{questionId,value}]；保留原始 draft/tables/requirements/relations/examples，回答不改 businessLogic，以免 contextDigest 改变。修改需求须新任务。前端提交手选表；非空显式选表是唯一表范围，后端不得从旧草稿 SQL 恢复已移除的表。仅在未显式选表时从 SQL 自动识别；最终1至20表。切换选表必须使旧提案及续轮引用失效，保留用户需求和 JSON 示例；示例字段超出当前表范围时澄清补表或修改字段，不偷偷扩大范围。已保存接口核对 endpointId/rowVersion；新接口可用上述临时草稿路由，无须先保存。保存为真实接口或切换应用后必须切换任务作用域并丢弃旧结果。

## 对话输入扩展（2026-10-15）

创建请求兼容新增 `examples?: {requestJson?: string, responseJson?: string}` 和 `refineTaskId?: string`。示例传 JSON 原文，缺失表示未提供；不传 null 或空串。每份最多 16 KiB UTF-8、嵌套最多 16 层，拒绝重复键、尾随 JSON、危险路径键。请求须对象，允许嵌套对象的点分标量路径；响应须对象或非空同形对象数组，首版不支持嵌套响应字段、数组参数。保留大整数及十进制精度。

`refineTaskId` 用于对已生成提案继续修改，与 `previousTaskId` 互斥。后端核对旧任务同接口、未取消、ready、静态校验通过和相同源版本，从服务端旧结果投影 requirements/assumptions/proposal 到本轮 `context.previousProposal`，不接收浏览器聊天历史作为可信旧提案。新轮采用新幂等键；未知创建结果重试复用原 payload/键和冻结上下文。

refine 后的澄清续轮只带 `previousTaskId + answers`，不再发送 refineTaskId；draft/tables/requirements/relations/examples 与被回答轮次相同，后端复用冻结 previousProposal。validate 刷新真实结构时仍使用冻结投影，当前有效任务不依赖祖先仍在 TTL 内。总上下文／请求／快照容量上限保持不变。

公共创建明确返回 `413 CLARIFICATION_HISTORY_LIMIT` 时，适配器透传该状态码和固定可行动文案；仅当本地尚未记录任务 ID 时释放被拒绝的准备快照，允许缩短回答后以同一键重试。已有任务快照不会删除。503、未知／畸形 413 或非创建请求的 413 均不能证明未接纳，仍按未知结果保留冻结请求；必须以相同 payload 和幂等键重试。

已确认对象示例返回列表后，后端在同一 responseJson 原文继续 refine 时，可从已验证的旧列表提案派生 `context.confirmedResponseShape`；该标记随上下文冻结，不接受浏览器同名字段，示例改变后不继承。遇到追问 `response_shape_array`，用户明确回答 `返回列表` 或 `confirm_array` 可确认多条结果，其他回答不会被猜测为确认。

界面默认隐藏表结构，当前通过“添加表”打开搜索弹窗，已选表按需查看结构；这不改变后端读取真实结构。右侧只展示 SQL 与校验诊断。“应用到草稿”仍经 validate 原子应用五字段；“前往测试工作台”仅导航，未应用提案须先应用，绝不隐式保存、执行或发布。

结构只由后端调用现有 MetadataController 有界缓存服务读取；不能信任浏览器结构。去掉 fetchedAt 后摘要，sourceRevision绑定draft、选表、保存版本、数据源revision及结构摘要。任何表读取失败都不调模型。并发及准备总时限有界，不借业务执行池。

validate 必须重新核对当前保存版本/数据源revision/结构和本地draft、明确选表，远端归属及ready状态；从远端proposal映射，不接收浏览器传入SQL提案。使用既有 Platform.analyzeSql、ParameterPolicy、ParamBinder 检查。首版无损映射 string/integer/number/boolean，其他参数类型/数组/非空envelope阻断。返回responseTemplate为空，随五字段补丁完整应用，必要的兼容性问题通过诊断说明。

前端SQL工具栏「SQL Agent」与「数据表」并列；数据表仍默认关闭。助手默认两栏：左侧对话、请求／返回 JSON 和澄清卡片，右侧 SQL 与静态校验状态，包含取消／重试和模型管理入口。顶部通过添加表/搜索弹窗管理选表，结构按需展示。关闭弹窗停止轮询；失败保留输入；不造假结果。

应用前调用validate，并再次核对验证等待期间本地draft未改变，原子更新上述五字段；只改编辑器草稿，不保存、执行或发布。一次撤销仅在应用后未继续修改时可用，避免覆盖新编辑。沿用原保存、测试、发布。

适配器临时快照最多100份/30分钟，重启后重新生成；公共服务专库的任务/幂等独立保留。错误400输入/映射、403本机边界、404归属、409版本/结构变化、413已确认的澄清容量拒绝、429忙碌、503未配置/服务不可用或结果不明。

## 工作台需求摘要持久化（编辑元数据）

接口草稿新增可空 `agentContext`：`{schemaVersion:1,datasourceId,requirements:{businessLogic,inputs:string[],outputs:string[]},relations:string[]}`。只保存用户编辑的需求摘要和业务关联说明；不保存聊天、表结构快照、提案或模型密钥。整个字段最多64 KiB，业务逻辑最多16 KiB，三个字符串数组各100项、每项最多4 KiB。缺字段的旧客户端保留同数据源已有上下文；显式null清空；切换数据源、强制删除绑定的数据源或回滚到其他数据源时清除旧上下文。

字段只影响草稿脏状态，不进入SQL执行指纹、测试证明和发布契约。用户点击现有保存操作时随草稿保存，Agent不自动保存。任务create的 `draft` 仍严格使用上文子集；将此字段中的requirements/relations作为顶层生成输入，不把 `agentContext` 整体塞进draft。

模型context补充调用方约束：`requestMethod` 为 GET/POST/PUT/DELETE，`requestParameterTypes` 为四种可无损映射标量类型，`requestPathStyle` 为 GET 的flat或POST/PUT/DELETE的dotted。GET参数必须直接对应同名顶层字段；不将data.id默默改成id。公共服务在生成提示与静态校验中遵循这些约束，工作台最终仍通过实际ParamBinder确认。

两层及公共服务持久化/模型输出均使用精确十进制JSON解析；contextDigest使用按键排序的规范JSON，避免默认值因Double舍入或指数格式变化而导致摘要不一致。

## 最新请求类型与校验失败说明（2026-10-16）

每轮 SQL 模型调用（包括澄清续轮、有限修复）会重复附加 `requestExampleContract`：从本轮冻结的 requestJson 派生的路径/传输类型清单，不含示例值。它优先于 currentParameters/currentSql 等历史参考，不覆盖或重写原上下文。生成参数、请求示例和 SQL 参数转换应同步适应最新输入；整数为 integer、带引号的数字为 string，null 仅确定 nullable。最新需求与示例明确冲突时追问，未提供示例时依据当前需求及真实结构生成。静态校验继续阻止类型漂移。

工作台对 VALIDATION_FAILED 的请求类型/路径和响应字段/形状错误返回固定、可操作的中文原因，其他失败继续使用本地通用文案；不直接透传上游诊断消息、模型内容或私有上下文。

## 调整现有草稿与表结构诊断（2026-10-17）

单表和 2–3 表查询计划的范围检查区分示例版本引用与查询时间语义。“根据最新要求”“按最新需求调整”“根据最新的出入参要求，输出 SQL”“根据最新入参示例和最新响应示例生成 SQL”中的“最新”仅指本轮要求或示例，不作为排序、取最新记录等查询条件。检查只归一化这些明确引用，原始需求与历史草稿保持不变；真正的“最新记录”“最新一条”、最早记录、排序、分页及“最新配置/版本”等未明确支持的查询语义仍须澄清，不能省略或猜测。最新请求示例的完整路径和类型、最新响应示例的字段及最终对象/数组形状继续优先于旧 SQL、参数和返回脚本；选表不足仍澄清补表或说明映射，不擅自扩大范围。

适配器准备上下文或应用前刷新时，读取所选表结构失败且携带下列已知错误码，保留对应状态码与错误码，使用固定安全文案；这不是直接透传底层异常消息：

| HTTP 状态 | 错误码 | 固定文案 |
| --- | --- | --- |
| 504 | `METADATA_TIMEOUT` | 读取所选表结构超时，请检查数据源连接或公司内网/VPN后重试 |
| 503 | `METADATA_UNAVAILABLE` | 无法读取所选表结构，请检查数据源连接与读取权限后重试 |
| 422 | `METADATA_TOO_LARGE` | 所选表结构超过支持上限，请缩小本次查询范围 |

上述安全诊断重新构造错误，不携带原异常消息、原因链、field、limit、details、私有连接信息或凭据。既有 400/404/429 输入、缺表和限流错误保持原处理；其他未知表结构异常仍返回通用 `503 SQL_AGENT_UNAVAILABLE`。准备总时限超时或非业务规则异常也保持通用不可用诊断，不能仅凭该错误判定模型不可用。

创建任务先准备真实结构，成功后才请求公共 Agent；结构读取失败不会调用模型或创建公共任务。首次准备失败时释放尚未完成准备的本地快照，恢复后可用相同输入和幂等键重试；已完成准备后发生的公共创建未知结果仍按原规则保留冻结请求，不推断为未接纳。

## 澄清回答的前端历史展示（2026-10-16）

澄清续轮开始前，前端按 previousTaskId/questionId 将本轮用户答案快照归档到原澄清消息；历史卡片只读展示原输入，不再显示“已回答或已过期”。另发新任务时也保留已填写的旧轮答案，没有输入的项不编造回复。归档不改变发送给后端的原有 trim、冻结上下文或幂等键语义。关闭重开同一接口弹窗保留内存记录；新对话、作用域切换仍清除，未引入浏览器或后端永久聊天存储。修复之前未被记录的历史答案不能据此补造。

## 返回脚本的生成阶段语法校验（2026-10-16）

公共 SQL 提案校验在检查 groovy-response.v1 描述符后，对 script 以 Groovy 5.0.8 构建语法 AST；缺失/错配括号、未闭合字符串等返回 GROOVY_SYNTAX，原有有限修复循环最多三次模型调用保持不变。注解、依赖加载、反斜杠转义按既有受限合同拒绝；不执行 AST 变换、字节码编译或生成脚本。ready 表示 SQL 与脚本语法已通过静态校验，应用端仍验证完整受限子集和列映射，runtimeVerified 仍为 false。连续语法修复失败不提供 ready 提案，工作台显示固定脚本语法提示，不透传上游消息。
