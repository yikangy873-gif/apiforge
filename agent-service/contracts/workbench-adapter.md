# SQL 工作台本机适配器（第一阶段）

用户已选择本机单用户开发，部署前接统一登录。`LINGYE_SQL_AGENT_MODE=local-single-user` 显式启用，默认关闭。

环境：`LINGYE_AGENT_URL`、`LINGYE_AGENT_CREDENTIAL`（仅后端）、`LINGYE_AGENT_TENANT=local`、`LINGYE_AGENT_CONSOLE_URL`、`LINGYE_SQL_AGENT_ORIGINS`（逗号分隔的精确工作台 Origin）。actor 固定 local-developer，resourceRef 绑定 appId/endpointId。仅允许 loopback remoteAddr 和 localhost/127.0.0.1/[::1] Host，不信任转发头；修改请求须 X-SQL-Agent-CSRF，出现的 Origin 必须匹配配置。生产必须替换身份解析器。

- GET `/api/sql/agent/status` → `{enabled,mode,csrfToken?,consoleUrl?,message}`。使用原已保留的 `/api/sql/` 管理子树；不提供 `/api/sql-agent/status` 别名，该旧地址仍可作为正式自定义业务路由。
- POST `/api/apps/{appId}/endpoints/{endpointId}/sql-agent/tasks` → 202 公共任务。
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

续轮可带 previousTaskId 和 answers:[{questionId,value}]；保留原始 draft/tables/requirements/relations，回答不改 businessLogic，以免 contextDigest 改变。修改需求须新任务。前端提交手选表，后端合并成功识别的SQL表；最终1至20表。新接口先保存得到 endpointId/rowVersion。

结构只由后端调用现有 MetadataController 有界缓存服务读取；不能信任浏览器结构。去掉 fetchedAt 后摘要，sourceRevision绑定draft、选表、保存版本、数据源revision及结构摘要。任何表读取失败都不调模型。并发及准备总时限有界，不借业务执行池。

validate 必须重新核对当前保存版本/数据源revision/结构和本地draft、明确选表，远端归属及ready状态；从远端proposal映射，不接收浏览器传入SQL提案。使用既有 Platform.analyzeSql、ParameterPolicy、ParamBinder 检查。首版无损映射 string/integer/number/boolean，其他参数类型/数组/非空envelope阻断。返回responseTemplate为空，应在差异中明确展示。

前端SQL工具栏「SQL Agent」与「数据表」并列；数据表仍默认关闭。助手左侧需求/关联/入参/出参/澄清，右侧SQL/参数/请求示例/响应差异，包含状态、取消/重新生成和管理模型。关闭停止轮询；失败保留输入；不造假结果。

应用前调用validate，并再次核对验证等待期间本地draft未改变，原子更新上述五字段；只改编辑器草稿，不保存、执行或发布。一次撤销仅在应用后未继续修改时可用，避免覆盖新编辑。沿用原保存、测试、发布。

适配器临时快照最多100份/30分钟，重启后重新生成；公共服务专库的任务/幂等独立保留。错误400输入/映射、403本机边界、404归属、409版本/结构变化、429忙碌、503未配置/服务不可用。

## 工作台需求摘要持久化（编辑元数据）

接口草稿新增可空 `agentContext`：`{schemaVersion:1,datasourceId,requirements:{businessLogic,inputs:string[],outputs:string[]},relations:string[]}`。只保存用户编辑的需求摘要和业务关联说明；不保存聊天、表结构快照、提案或模型密钥。整个字段最多64 KiB，业务逻辑最多16 KiB，三个字符串数组各100项、每项最多4 KiB。缺字段的旧客户端保留同数据源已有上下文；显式null清空；切换数据源、强制删除绑定的数据源或回滚到其他数据源时清除旧上下文。

字段只影响草稿脏状态，不进入SQL执行指纹、测试证明和发布契约。用户点击现有保存操作时随草稿保存，Agent不自动保存。任务create的 `draft` 仍严格使用上文子集；将此字段中的requirements/relations作为顶层生成输入，不把 `agentContext` 整体塞进draft。

模型context补充调用方约束：`requestMethod` 为 GET/POST，`requestParameterTypes` 为四种可无损映射标量类型，`requestPathStyle` 为 GET 的flat或POST的dotted。GET参数必须直接对应同名顶层字段；不将data.id默默改成id。公共服务在生成提示与静态校验中遵循这些约束，工作台最终仍通过实际ParamBinder确认。

两层及公共服务持久化/模型输出均使用精确十进制JSON解析；contextDigest使用按键排序的规范JSON，避免默认值因Double舍入或指数格式变化而导致摘要不一致。
