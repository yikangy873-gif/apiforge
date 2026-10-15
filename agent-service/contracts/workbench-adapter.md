# SQL 工作台本机适配器（第一阶段）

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

续轮可带 previousTaskId 和 answers:[{questionId,value}]；保留原始 draft/tables/requirements/relations/examples，回答不改 businessLogic，以免 contextDigest 改变。修改需求须新任务。前端提交手选表，后端合并成功识别的SQL表；最终1至20表。已保存接口核对 endpointId/rowVersion；新接口可用上述临时草稿路由，无须先保存。保存为真实接口或切换应用后必须切换任务作用域并丢弃旧结果。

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

模型context补充调用方约束：`requestMethod` 为 GET/POST，`requestParameterTypes` 为四种可无损映射标量类型，`requestPathStyle` 为 GET 的flat或POST的dotted。GET参数必须直接对应同名顶层字段；不将data.id默默改成id。公共服务在生成提示与静态校验中遵循这些约束，工作台最终仍通过实际ParamBinder确认。

两层及公共服务持久化/模型输出均使用精确十进制JSON解析；contextDigest使用按键排序的规范JSON，避免默认值因Double舍入或指数格式变化而导致摘要不一致。
