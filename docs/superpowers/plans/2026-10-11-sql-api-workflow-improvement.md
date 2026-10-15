# 灵页 SQL 接口配置完善 Implementation Plan

> 2026-10-15 状态核对：功能已实现；T9 历史浏览器补验的证据映射仍保留，不能仅凭后续测试数结案。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

> **For agentic workers:** 执行时使用 subagent-driven-development 或 executing-plans，按任务勾选推进。契约先确定，再并行前后端；每阶段验收后进入下一阶段。已根据用户“推进计划”开始实施；按实测证据更新状态，不提交 Git。

**Goal:** 将手工配置 SQL、入参、返回结果、测试和发布连成可靠的工作流，保持页面说明精简，并明确验证复杂 PostgreSQL SQL 的兼容范围。

**Architecture:** 保留 Vue 配置台与现有 Platform、ScriptPolicy、ParamBinder、ScriptExecutor、JdbcSqlSession 执行链。后端统一分析、参数绑定、结果选择和响应封装；前端采用单一参数配置、真实结果和独立的编辑/测试/发布状态。按职责提取正在修改的逻辑，不开展与本目标无关的整体重写。

**Tech Stack:** 现有 Vue 3、TypeScript、Vite、Vitest；Java 21、JSQLParser、JDBC、Jackson、JUnit；PostgreSQL 12 基线和实际部署版本。构建依赖以当前文件及执行阶段核验结果为准。

---

## 1. 范围与交付顺序

本轮完善聚焦“手工配置 SQL 发布接口”。保留应用、数据源、接口和修订的现有组织方式。AI 生成 SQL、多数据库引擎、任意脚本执行、复杂审批系统不进入这轮计划。

| 阶段 | 任务 | 交付结果 | 开始条件 |
| --- | --- | --- | --- |
| 0 基线 | T0 | 可复现的构建、测试和入口记录 | 无 |
| 1 配置可信 | T1 | 所见配置与保存、执行行为一致 | T0 |
| 2 SQL 与结果可信 | T2、T3 | 统一诊断、真实字段与响应预览 | T0；T2/T3 可独立开发 |
| 3 主流程贯通 | T4、T5、T6 | 单一参数表、SQL 工作区、保存并测试、发布闭环 | T1；T3 契约支持 T5/T6；T2 支持 SQL 诊断 |
| 4 复杂请求增强 | T7、T8 | 默认值/可空、受控数组与 JSON、复杂写入边界 | 阶段 3 验收通过 |
| 5 交付验收 | T9 | 回归报告、当前能力说明、接口文档 | 每阶段持续回归，最终覆盖 T0–T8 |

**实施记录：** 阶段 0–4 已落地，T9 自动化/文档完成；最后一轮浏览器点击复验受工具限制，已明确留项。新增参数能力已随本轮交付。最终回归、截图与明确限制见 [验收报告](../../改造/2026-10-11-配置流程验收.md)。

## 2. 产品规则

1. SQL 原文是执行依据。保留 CTE、嵌套查询、表达式、类型转换、多语句；参数面板不将其改造成受限查询表单。
2. 同一个参数只有一份配置。SQL 识别和 JSON 导入提供输入，不能各自维护一套相互覆盖的数据。
3. 已保存、测试通过、可发布、线上版本分别有服务端依据。未保存测试可以预览，但不取得发布资格。
4. 出参来自选定结果集元数据，最终报文使用正式调用的封装逻辑。无法确定的类型显示“待验证”，不用 string 或虚构示例冒充。
5. 草稿保存不改当前线上快照；发布仍是明确操作，不因测试成功自动上线。
6. 页面常驻文本以名称、必要标签、短状态为主。问题定位到字段/语句，详细解释按需展开；不生效的控件移出主流程。
7. 测试回滚事务性变更；正式执行成功才提交；失败停止后续语句；结果未知不重试。不将事务回滚描述为能撤销所有数据库外部副作用或序列变化。
8. 保持已有接口调用地址、返回外形、修订和历史配置兼容。需要改变参数或出参编码时，通过新草稿和重新发布生效，不静默改变线上快照。

## 3. 文件与职责

工作区根目录：`/Users/yangyikang/lp/lingye`。下表路径均相对该根目录；文件职责以最终实现为准：无损参数合并集中于 workflow.ts，SQL 工作区由 EditorView 与 CodeEditor 组合，未为拆分而新增空壳组件。

| 文件 | 处理方式与职责 |
| --- | --- |
| `frontend/src/views/EditorView.vue` | 保留页面装配；抽离参数同步、结果展示及工作区组件 |
| `frontend/src/stamp.ts` | 拆分完整编辑状态与执行配置比较，避免一个指纹承担两个职责 |
| `frontend/src/json/params.ts` | 参数校验、示例导入；`frontend/src/workflow.ts` 放无损合并规则 |
| `frontend/src/sql/analyze.ts` | 保留词法辅助识别；正式语法/策略判断接服务端，移除不可靠的输出权威推断 |
| `frontend/src/types.ts`、`frontend/src/api/client.ts` | 增量接入分析、结果、参数扩展契约 |
| `frontend/src/components/CodeEditor.vue` | 接入行号、高亮、缩进、定位；不在组件内执行业务 SQL |
| `frontend/src/views/EditorView.vue`、`frontend/src/components/CodeEditor.vue` | SQL、诊断和执行设置组合为工作区 |
| `frontend/src/components/editor/ParameterPanel.vue` | 新建；统一参数表、导入和测试值入口 |
| `frontend/src/components/editor/ResultPanel.vue` | 新建；真实列、行、报文及逐句执行状态 |
| `frontend/src/open/call.ts`、`frontend/src/testResult.ts` | 统一响应展示和短状态，不生成虚构成功数据 |
| `server/src/main/java/com/lingye/server/contract/Platform.java` | 现有管理/调用门面，接入统一分析、结果选择和参数新字段 |
| `server/src/main/java/com/lingye/server/contract/ContractServer.java` | 当前契约 HTTP 路由新增分析入口 |
| `server/src/main/java/com/lingye/server/admin/AdminCompatController.java` | 若仍为受维护的 Boot 入口，同步管理契约并验证构建 |
| `server/src/main/java/com/lingye/server/sql/ScriptPolicy.java`、`SqlText.java` | SQL 策略、位置和参数识别；保留执行前检查 |
| `server/src/main/java/com/lingye/server/sql/SqlSession.java`、`JdbcSqlSession.java`、`ExecutionReport.java` | 传递真实字段元数据、行和执行结果 |
| `server/src/main/java/com/lingye/server/sql/ResultSelector.java` | 新建；测试与正式共用结果集选择 |
| `server/src/main/java/com/lingye/server/contract/ResponseRenderer.java` | 新建；从现有封装逻辑提取，测试预览与正式调用共用 |
| `server/src/main/java/com/lingye/server/engine/ParamBinder.java` | 参数缺失、null、类型、默认值及扩展类型绑定 |
| `docs/SQL配置规范.md`、`docs/改造/03-接口契约.md`、`docs/本机启动说明.md` | 随能力验收更新事实、契约及可执行启动方式 |

## T0 建立可复现基线

**涉及：** `frontend/src/sql/checks.test.ts`、`server/pom.xml`、`server/src/test/java/com/lingye/server/support/TestPaths.java`、启停脚本与启动文档。

- [x] 记录实际监听进程、工作目录、入口类和前端代理。当前前端代理指向 18080；仓库同时存在 Boot 源码和启动脚本，不能以文档中的“已迁移”替代实际验证。
- [x] 从干净构建核对 Maven 配置与源码依赖：当前 pom 未列出源码所引用的全部 Boot 相关依赖，将构建结果与运行中的历史 class 文件区分。修复范围仅为建立可维护的构建入口；不顺带迁移存储架构。
- [x] 将前端测试中的 `/home/box/lp/lingye/...` 样例路径改为按测试文件定位的仓库路径，保留原始样例断言；后端 PG 二进制路径继续通过 `LINGYE_PG_BIN` 传入。
- [x] 运行现有单元测试、构建和隔离 PG 集成测试，记录既有失败、缺失环境与测试结果，禁止删除断言或将失败用例跳过以获得通过。
- [x] 在 `docs/改造/2026-10-11-配置流程基线.md` 记录命令、入口、PG 版本和失败清单，不记录凭证。

**验收：** 新的工作目录可按文档重现构建和测试；成功记录不依赖旧 `target/classes`；用于集成测试的数据库与用户已有业务库分离。

## T1 配置生效与状态修正

**涉及：** `EditorView.vue`、`stamp.ts`、`types.ts`；新建 `frontend/src/stamp.test.ts`，补充 `frontend/src/open/call.test.ts`。

- [x] 为“只修改名称、返回形状、模板、成功/失败码”分别补充未保存状态用例；明确完整编辑比较覆盖全部持久化配置，排除 rowVersion、时间戳和服务端测试记录。
- [x] 独立保存状态、测试适用性与发布资格。执行类修改失效测试；响应配置修改至少重新验证封装，不得把未保存响应直接当作已发布配置。
- [x] 移除未接后端的启停、分组、事务、默认值、说明、总条数、空值格式、时间格式、脱敏等可编辑占位项。默认值和说明在 T7 完成持久化后再恢复。
- [x] 将 `maxReturnRows` 对应标签改为“每句最多返回行数”，`maxAffectedRows` 为“每句最多写入行数”；事务用真实状态展示，取消可随意关闭的假开关。
- [x] 修改 SQL 或相关配置后，保留历史测试供查看并标注“已过期”；不继续将旧出参标成当前 SQL 的解析结果。
- [x] 先对齐现有标量参数的 null 校验：旧可选参数在后端允许 null，前端不得单独拒绝；新的 required/nullable/default 完整模型在 T7 引入。
- [x] 409 冲突时保留本地编辑内容，展示最新服务端版本和重新加载入口，不静默覆盖用户编辑，也不自动强制重试保存。

**验收：** 每个保留的输入项保存后重新打开一致；修改响应结构有未保存提示；关闭页面保护覆盖这些修改；旧测试不能用于发布新配置；修改草稿不影响线上版本。

## T2 统一 SQL 分析与复杂语法诊断

**涉及：** `analyze.ts`、`client.ts`、`types.ts`、`ScriptPolicy.java`、`SqlText.java`、`Platform.java`、维护中的管理路由；扩展 `ScriptPolicyTest`、`SqlTextTest`，新增 `SqlAnalysisContractTest`。

- [x] 新增不执行业务 SQL 的 `POST /api/sql/analyze`。输入为 SQL、GET/POST；输出参数、语句顺序、读写性质、预测输出和结构化诊断。无须先保存接口。
- [x] 复用服务端策略解析器，不创建第三套 SQL 规则。输出预测与数据库执行验证明确分开；不能解析的方言返回具体能力限制，不显示“SQL 已通过”。
- [x] 诊断带语句序号；能可靠取得时提供原始 SQL 的行列位置。位置暂不可确定时显示语句定位，不能伪造精确红线。
- [x] 前端继续快速提取命名参数，但后端诊断负责语法/策略结论。编辑时防抖请求，丢弃旧请求响应；服务端不可用时显示“未验证”，不能退化成假通过。
- [x] 修复乘法被视为星号、CTE 顶层写操作漏判、嵌套字段被误当顶层出参。`SELECT *`、无 WHERE 更新、GET 写入等现有门禁仍由服务端拒绝。
- [x] 建立共同样例：原始第八节 WITH、乘法、UNION/EXCEPT/INTERSECT、窗口函数、LATERAL、DISTINCT ON、重复命名参数、注释/美元引号中的分号、`:id::numeric`、CTE 顶层 UPDATE。

**拟定分析响应，字段名在本阶段锁定：**

```ts
interface SqlAnalysisResponse {
  parameters: string[]
  statements: {
    index: number
    kind: 'read' | 'write' | 'unsupported'
    predictedColumns: string[] | null
  }[]
  diagnostics: {
    code: string
    severity: 'error' | 'warning'
    message: string
    statementIndex: number | null
    range: { startLine: number; startColumn: number; endLine: number; endColumn: number } | null
  }[]
  status: 'valid' | 'invalid' | 'unverified'
}
```

`valid` 仅表示静态检查通过；预测列无法确定时为 null，不构造错误字段。

**验收：** 原始 WITH 不改写且预测 `manualrecovery`；乘法放行、通配符仍拒绝；CTE 后的 UPDATE 在 GET 下被拒绝；分析过程不打开业务执行事务、不创建接口修订。

## T3 真实出参与统一响应预览

**涉及：** `SqlSession.java`、`JdbcSqlSession.java`、`ExecutionReport.java`、新建 `ResultSelector.java` 和 `ResponseRenderer.java`、`Platform.java`、前端测试契约；新建 `ResultSelectorTest`、`ResponseRendererTest`，扩展 `ContractPgTest`。

- [x] 提取结果选择规则：整段成功后选择最后一个有结果集的成功语句，包含 DML RETURNING；零行结果也有字段；没有结果集时来源为 null。失败/未知不能渲染成成功响应。
- [x] JDBC 读取列名、数据库类型及可空信息；返回零行时也保留元数据。前端类型是 JSON 表现类型，不以数据库类型名称直接冒充 JSON 类型；无法确定时用 unknown。
- [x] 将同一规则用于 `outputFields`、预览结果和正式返回，修复纯 RETURNING 无出参以及 SELECT 后 RETURNING 不一致。
- [x] 从现有 `shaped` / 外壳 / 结果码逻辑提取共用渲染器；保持旧 rows、array、object、模板语义。object 多行取首行的现有行为在结果面板用短提示表明，不悄悄改变旧接口。
- [x] 在测试请求增量支持当前响应配置；旧请求未带时使用已保存配置。成功测试响应新增真实结果与最终响应预览，保留既有 outcome、outputFields、statements 等字段供旧客户端使用。
- [x] 保留现有执行上限：超过 `maxReturnRows` 仍失败回滚。表格预览最多 100 行，截断发生在执行已成功之后，显示实际返回行数与预览行数，不能用截断绕开执行限制。最终响应预览先使用完整结果渲染；序列化超过 256 KiB 时省略 body 并设置 omitted=true，不将截断报文显示为完整响应。
- [x] 不把原始测试数据行自动持久化到配置/修订或审计日志；既有测试记录只保留必要状态和元数据。前端关闭面板可暂存当前测试结果。

**测试响应增量结构：**

```ts
interface TestResultDetail {
  result: {
    statementIndex: number | null
    columns: {
      name: string
      dbType: string
      jsonType: 'string' | 'number' | 'boolean' | 'object' | 'array' | 'null' | 'unknown'
      nullable: boolean | null
    }[]
    rows: Record<string, unknown>[]
    rowCount: number
    previewTruncated: boolean
  }
  responsePreview: { status: number; body: unknown; omitted: boolean }
}
```

omitted=true 时 body=null，仅表示超过预览体积；正常响应本身为 null 时 omitted=false。

**验收：** 同一受控输入下，预览与正式调用的返回结构和编码规则相同；不要求时间函数、自增序列等两次执行的值相等。WITH、RETURNING、零行、NULL、多个结果集均选对来源，字段类型不再统一显示 string。预览省略不影响服务端测试通过状态，但前端必须明确显示“报文过大，未预览”。

## T4 合并入参配置

**涉及：** `params.ts`、新建 `paramSync.ts` 与 `paramSync.test.ts`、`ParameterPanel.vue`、`EditorView.vue`。

- [x] SQL 新识别参数自动进入同一张参数表，重复引用只占一行。没有可靠类型证据时标为待确认；类型转换可提供建议，但不擅自覆盖已有配置。
- [x] 重新识别保留同名参数的人工类型、必填规则及测试值；SQL 移除绑定后标记“未使用”，仅用户明确删除时才移除参数定义。
- [x] JSON 输入改为“导入示例”面板，解析成功后显示新增/冲突清单并应用。未完成 JSON、清空输入、取消导入均不改变现有参数表；默认合并，不自动删除缺少的字段。
- [x] 明确 `name` 为调用方请求键，也是 SQL 占位符名称。`sourceKey` 仅保留导入溯源和旧数据兼容，不再暗示运行时字段映射。
- [x] 参数表常驻“名称、类型、必填、测试值”；高级项行内展开。字段错误贴近对应行，点击 SQL 参数可定位参数行。
- [x] 保存时服务端校验 SQL 使用的参数均有定义，前后端参数名称统一为 ASCII 字母/下划线开头、后接字母数字下划线，长度不超过现有 SQL 绑定器上限。历史不合规则配置加载可见，不能静默重命名。

**验收：** 修改 SQL、重新识别、导入 JSON 都不丢失人工配置；同名绑定不重复生成；空白新接口不预置业务 SQL/参数；每次测试使用本次输入值，示例值不写入 SQL。

## T5 SQL 工作区与精简界面

**涉及：** `SqlWorkspace.vue`、`ResultPanel.vue`、`CodeEditor.vue`、`EditorView.vue`、`styles.css`。

- [x] 顶部压缩为名称、方法、路径、数据源和版本状态；SQL 占主体，参数与结果在同一工作区按需展开。宽屏并排，窄屏上下排列，避免表格内容挤到不可编辑。
- [x] 接入现有编辑器行号与高亮，补缩进、查找、跳转、可调整高度和全屏；原文、中文注释、字符串、美元引用、命名参数及 cast 原样保留。
- [x] 将执行限制放折叠区，保留当前有效值摘要。合并重复的“解析结果”和“返回字段”，保留一份入参、一份出参。
- [x] 格式化使用 PostgreSQL 方言能力明确的实现；接入前核实官方文档、许可和现有依赖适配，并锁定版本。格式化必须可撤销、失败保留原文；无法通过复杂样例时保留编辑功能，不把仅去空白命名为格式化。
- [x] 测试面板支持表单/JSON 切换并保留人工值；结果支持表格/最终 JSON/逐句状态。错误列表点击跳转语句或参数，不只在顶部报告问题数量。
- [x] 移除自动生成但不准确的介绍语和内部实现说明。常态使用“未保存”“待测试”“已过期”“可发布”；SQL 规范放帮助入口。

**验收：** 1366×768 视口首屏能进入 SQL 编辑，长 SQL 可放大；1024 宽度没有无法操作的主表单横向溢出；不换主 Tab 可完成改 SQL、填值、测试、看返回；错误定位和键盘操作可用。

## T6 保存、测试、发布闭环

**涉及：** `EditorView.vue`、`client.ts`、`open/call.ts`、`Platform.java` 的修订和测试校验；扩展 `OptimisticLockAndRollbackTest`、`ContractOptimizeTest` 和前端流程测试。

- [x] 主动作按状态显示“保存并测试”“重新测试”“发布”；保留独立保存草稿。保存并测试先完成保存，再用服务端返回的当前修订发起一次测试。
- [x] 新建接口通过保存并测试建立 ID，再测试；保存失败、冲突或接口切换后不继续后续请求。
- [x] 保存和测试期间用户继续编辑时，用发起请求时的快照关联结果；晚到结果只能归属旧版本，不能把当前新内容标为通过。
- [x] 未保存试运行可显示结果并标明来源，但发布只认后端对应已保存修订、数据源版本和当前配置的有效测试证明。
- [x] 响应形状/模板和业务码发生变化后，保存并重新完成响应验证；服务端决定是否复用 SQL 执行证据，前端不自行放宽发布门禁。
- [x] 发布成功展示实际调用地址、请求示例和最终返回示例；GET 使用 query、POST 使用 JSON。正式试调用保留独立入口，明确其提交语义，不用正式调用替代测试。
- [x] 回退仍复制为新草稿，测试通过后再发布；已有线上快照不会因编辑、保存、测试或回退草稿改变。

**验收：** 未保存/未通过/过期配置不能发布；重复点击不重复执行；测试不提交事务性写入；正式成功提交一次；未知结果不自动重试；草稿和线上状态显示一致。

## T7 标量参数契约完善

**涉及：** `ParamBinder.java`、`Platform.java` 中 Param、快照、持久化和加载；前端 `types.ts`、`params.ts`、参数面板；扩展 `ParamBinderTest`、修订兼容和 HTTP 契约测试。

- [x] 在参数定义增量加入 `nullable`、`hasDefault`、`defaultValue`、`description`、`exampleValue`。`exampleValue` 仅用于测试填充；`defaultValue` 才参与正式缺值处理。
- [x] 旧配置没有 nullable 时沿用旧后端规则 `nullable = !required`；旧配置 `hasDefault=false`。不因模型升级改变已发布接口行为，保留旧 null 类型的兼容加载。
- [x] 固定缺值规则：有默认值时仅缺键使用默认值；显式 null 由 nullable 决定；无默认值且 required 时缺键报错；其余缺键仅在 nullable 时绑定 null。拒绝 required 与 hasDefault 同时为 true，以及可选、不可空、无默认值的矛盾配置。
- [x] 默认值在保存时按声明类型校验，区分未设置与 0、false、空字符串、null；参数说明、测试示例和默认值保存/加载/快照完整往返。
- [x] 前后端统一必填、空值与类型错误；GET 字符串转换后与 POST 共用同一绑定规则。暂不增加字段级 body/query/path 混合来源映射。

**验收：** 缺键、显式 null、错误类型、0/false 默认值分别有用例；刷新、重启、修订回退不丢配置；测试与正式一致；SQL 的 `WHERE col = :p` 不会因 p 可选就自动删除条件。

## T8 复杂请求和 SQL 能力扩展

**涉及：** `ParamBinder.java`、`SqlText.java`、`ScriptPolicy.java`、`ScriptExecutor.java`、`JdbcSqlSession.java`、平台契约与修订模型；新增 `StructuredParamPgTest`，扩展 `AffectedRowsGuardTest` 和复杂 SQL 集成测试。

- [x] 首批增加顶层标量数组参数：integer/number/string/boolean 元素，声明元素类型；同一数组元素类型一致，第一版不接受嵌套数组和 null 元素。通过 JDBC 类型化数组绑定，支持显式 cast 的 `= ANY(:ids::bigint[])` 等形式；空数组匹配零项，不拼接 IN 文本。
- [x] 增加显式 json/jsonb 参数类型，支持对象或数组整体作为一个值；通过类型化绑定传入，用户在 SQL 内用数据库 JSON 运算提取字段。未声明的对象不自动展平成新参数，也不插入 SQL 片段。
- [x] 参数声明仅允许白名单数据库类型，声明类型与 cast 不匹配时给字段错误；数组/JSON 首批限定 POST，GET 遇到这些类型返回明确不支持，避免隐含编码规则。
- [x] 对 JSON/JSONB 和 SQL 数组出参建立结构化编码，并用修订内的编码版本区分旧快照：旧接口原有字符串表现保留；显式升级的新草稿测试通过后才采用结构化对象/数组。
- [x] 用 PG12 和部署版本验证窗口函数、LATERAL、DISTINCT ON、集合运算及复杂 CTE，逐项记录“解析通过、执行通过、结果正确”，不以一个 WITH 示例代表全部 SQL 方言兼容。
- [x] 单独验证写入 CTE 的影响行数来源：外层 SELECT 返回数不能替代实际写入数。对不能可靠计数的结构，分析阶段直接给出限制原因，执行阶段保留保护；不得通过关闭门禁或将未知计数当零完成兼容。
- [x] 形成 `docs/复杂SQL能力矩阵.md`，列明写 CTE 可支持结构和拒绝结构。用户原始只读 WITH 必须原样通过；如需扩展写 CTE，只在计数、超限回滚、触发器等验证完成后将对应结构标为支持。
- [x] 提供可选筛选、列表筛选、固定字段 CASE 排序、多语句写后查等短示例。动态标识符不使用请求原文拼接；本轮不加入任意 SQL 模板语言或跨语句脚本变量。

**验收：** `[1,2]`、空数组、混合类型错误、嵌套 JSON、恶意字符串均按声明值绑定；结构化结果在新旧编码版本下兼容；写 CTE 不能可靠计数时在执行前有明确诊断，不能声称全面支持。

## T9 回归、文档与交付

**涉及：** 现有前后端测试、`docs/SQL配置规范.md`、`docs/本机启动说明.md`、`docs/改造/03-接口契约.md`；新建 `docs/改造/2026-10-11-配置流程验收.md`。

- [x] 每阶段运行受影响测试及必要集成；完成前端 117 项、后端 PG12/PG16 各 59 项全集及构建，随后新增完整 CRUD HTTP 实库回归在双版本各 1 项通过（当前共 60 项，补充阶段只运行新增用例）。浏览器已走通创建、保存并测试、发布；真实 HTTP 覆盖预览与正式响应一致，纯排版使用响应式截图验收。
- [ ] 最后一轮新增交互浏览器复验：当前工具点击无效、旧标签操作超时，页内确认、导入差异和发布文档切换的最终点击复验待补；逻辑测试、接口验证及页面截图已完成。该限制见验收报告。
- [x] 在隔离临时库完成查询、RETURNING 写入、失败回滚、多语句和复杂查询验证；超时/断连/提交未知路径使用可控模拟会话回归，未宣称真实网络断线演练通过；不使用用户现有员工数据执行写入回归。
- [x] 对旧配置备份副本验证升级加载、保存、重新启动、已发布快照和回退。备份密钥与配置按现有保护方式保存，不打印或写入报告。
- [x] 更新接口文档入口，使请求参数、GET/POST 示例、返回形状和错误来自当前明确选定的草稿/发布版本；不混用新草稿参数与旧线上地址行为。
- [x] 更新过时 SQL 文档、实际入口和 Mac/Linux 启动命令。依赖或进程未验证的路径不写成“可用”。
- [x] 验收报告逐项记录通过、失败或缺少环境，附样例和实际命令。PG12 没有实跑时，明确记为未验证，不宣称已兼容。

## 4. 最小回归集与通过标准

| 编号 | 场景 | 必须观察到的结果 |
| --- | --- | --- |
| A01 | 第八节原始 WITH | 原文保留；参数 staffId/orderId；只读；最终列 manualrecovery |
| A02 | `SELECT 2 * 3 AS total` | 不误报星号，真实值 6，JSON number |
| A03 | SELECT 星号/UPDATE 无 WHERE/GET 写入 | 服务端拒绝；前端定位对应语句 |
| A04 | `UPDATE ... RETURNING id` | 测试/正式均选择 RETURNING 结果列 |
| A05 | `SELECT 1 AS old; SELECT 2 AS current` | 来源第 2 句，只有 current 列 |
| A06 | SELECT 后 RETURNING / RETURNING 后 SELECT | 按最后一个结果集统一选择，零行仍有元数据 |
| A07 | 第二句失败 | 第一句事务性变更回滚，后续跳过，无成功报文 |
| A08 | 缺键/null/0/false/错误类型 | 前后端和 GET/POST 的约定一致，定位参数名 |
| A09 | JSON 导入中间态及取消 | 现有参数和人工配置不丢失 |
| A10 | 改 SQL 后旧请求晚到 | 旧结果标过期，不刷新当前通过状态 |
| A11 | 只改响应模板/名称/结果码 | 未保存可见；保存往返正确；未保存配置不能发布 |
| A12 | rows/array/object/自定义外壳 | 预览使用正式渲染规则，零行/null/多行行为一致 |
| A13 | 并发保存与回退 | 409 不丢本地编辑；回退建新草稿；线上不变 |
| A14 | 数组与 JSON 新能力 | 类型化绑定；空数组、混合类型、结构化返回版本明确 |
| A15 | 超时、断连、提交无法确认 | 状态如实，无自动重复执行 |
| A16 | 旧接口升级与重启 | 已发布 SQL、参数、地址、响应编码保持一致 |

**前端可直接补入的已知故障回归示例：**

```ts
import { expect, it } from 'vitest'
import { analyzeScript } from './analyze'

it('乘法不是通配符', () => {
  const result = analyzeScript('SELECT 2 * 3 AS total', {
    method: 'POST', maxAffectedRows: 1,
  })
  expect(result.errors).toEqual([])
})
```

服务端分析接管后，A01/A03 的权威结论由分析契约测试负责；前端只测试请求去抖、过期响应丢弃和正确呈现，避免重新实现一份 SQL 引擎。

**绑定缺值语义的用例数据：**

```json
[
  {"name":"limit","required":false,"nullable":false,"hasDefault":true,"defaultValue":0,"payload":{},"expected":0},
  {"name":"enabled","required":false,"nullable":false,"hasDefault":true,"defaultValue":false,"payload":{},"expected":false},
  {"name":"limit","required":false,"nullable":false,"hasDefault":true,"defaultValue":10,"payload":{"limit":null},"expectedError":"limit"},
  {"name":"id","required":true,"nullable":false,"hasDefault":false,"payload":{},"expectedError":"id"}
]
```

## 5. 验证命令

前端工作目录 `/Users/yangyikang/lp/lingye/frontend`：

```sh
npm test
npm run build
```

预期：Vitest 全部目标用例通过；TypeScript 和 Vite 构建成功。功能改动先运行相应测试文件，再在阶段交付时运行完整前端集。

后端工作目录 `/Users/yangyikang/lp/lingye/server`，先完成 T0 的构建入口核验：

```sh
mvn -Dtest=SqlTextTest,ScriptPolicyTest,ScriptExecutorTest,ParamBinderTest,AffectedRowsGuardTest,UnknownTransactionTest test
mvn -DskipTests package
```

预期：指定测试零失败，打包成功。若 PATH 无 Maven，使用基线核实的绝对 Maven 路径，不依赖文档中的另一台机器路径。

隔离 PostgreSQL 集成测试使用已核验版本的 `LINGYE_PG_BIN`，例如本机具备该安装时：

```sh
LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin mvn -Dtest=ContractPgTest test
```

预期：由用例创建临时数据库，测试退出后清理；回滚断言和最终响应断言通过。对 PG12 使用其实际安装目录重复同一兼容集；缺环境记录缺口。

## 6. 执行组织与停止条件

- 同一阶段：后端负责分析/结果契约；前端负责状态和工作区；回归工作使用已冻结契约并行准备样例。
- `EditorView.vue` 和 `Platform.java` 各指定单一编辑者，避免多个任务同时改同一大文件；按任务边界提取组件和服务后再分工。
- 每次交付提供可查看页面、通过的验证和仍受限的能力；不以“按钮已有”“测试有代码”代替实际可用。
- 新能力若影响旧线上接口、无法可靠统计写入数、或返回与预览规则不一致，停止该项发布并修复；其它已独立通过的阶段继续交付。
- 已实施并更新验收证据，遵守现有“不自动提交 Git”的约定。最终限制与浏览器复验状态见验收记录。
