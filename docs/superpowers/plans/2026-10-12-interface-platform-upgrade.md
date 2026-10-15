# 灵页接口平台能力补齐与改造方案 Implementation Plan

> 2026-10-15 状态核对：阶段 A/B 已交付，阶段 C 部分完成、D 尚未开始。正文缺口表是设计前快照；SQL 库、流程/映射、元库和连接池已落地，C3 限流/持久调用日志有后续实现；其余 C/D 待办保留。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 参考 oss-service-interface 的配置执行机制，将灵页扩展为支持 SQL 复用、参数映射、同库步骤编排、批量执行和多结果返回的可视化接口平台。

**Architecture:** 保留现有脚本模式和调用契约，增加可选流程模式；两种模式共享参数校验、SQL 安全检查、事务、测试和发布规则。配置持久化接入 PostgreSQL 元库，发布时冻结完整依赖版本，执行时按步骤使用统一请求上下文。

**Tech Stack:** 现有 Java 21、Spring Boot、PostgreSQL、JDBC/HikariCP、Vue 3、TypeScript；优先复用仓库已有组件。

---

## 1. 结论与范围

灵页已经具备 SQL 接口的基本闭环：数据源配置、参数校验、SQL 检查、多语句事务执行、测试回滚、发布快照、版本回退和调用记录。主要差距是配置的表达能力和持久化运行能力。

推荐按“运行底座 → 同库配置能力 → 批量与管理能力 → 按需兼容”分期。第一轮产品目标是：用户能够在页面上配置“查询客户 → 校验存在 → 写入业务记录 → 查询详情 → 组装返回”，整条链路在同一事务执行，并可看到每个步骤的测试结果。

本方案依据 2026-10-12 两个本地目录的源码核对，属于改造设计；本轮未运行参考后端，也未重新执行灵页全量回归。文中的“已有”表示源码及对应入口存在，不代表已完成新的部署验收。

参考目录没有 Maven/Gradle 构建文件、配置表 DDL 和完整服务配置加载实现。它能够证明设计和部分执行代码存在，不能作为完整运行基准。灵页既有需求明确“一接口一数据源”；跨库编排属于后续需求扩展。

## 2. 当前已具备的能力

以下能力应保留和扩展，避免重复开发或倒退：

- 数据源连接验证、密码密文保存、引用检查及连接配置版本检查。
- SQL 解析、命名参数绑定、GET 只读约束、DDL/事务控制命令限制。
- 多条 SQL 同一连接顺序执行；测试回滚、正式调用提交；失败停止后续语句；不自动重试写入。
- 参数必填、nullable、默认值、标量数组、JSON/JSONB。JSON 整体绑定已支持，嵌套字段独立映射尚未支持。
- 数组及 JSON 结果的 structured 编码，以及兼容既有调用方的 legacy 编码。
- 草稿与已发布快照隔离、测试门禁、历史修订列表、历史版本恢复为新草稿后重测发布。
- 保存接口时携带 rowVersion 的冲突检测。当前缺省 rowVersion 仍允许更新，属于需要收紧的兼容行为。
- 最后一个实际结果集选择、rows/array/object 返回外形、单占位 JSON 返回外壳和可配置结果码。
- 调用记录、requestId、错误编号、基础脱敏及版本页面。

依据：`ParamBinder.java`、`JdbcSqlSession.java`、`ScriptExecutor.java`、`ResultSelector.java`、`Platform.java`、`ResponseRenderer.java`，以及 `EditorView.vue`、`ParameterPanel.vue`。旧的功能清单和阶段验收报告有部分落后于代码的描述，不能直接用于判定缺口。

## 3. 能力差距清单

优先级说明：P0 是可靠扩展的基础或多人上线前门槛；P1 是本轮产品价值；P2 是后续按业务需求增加的能力。

| 能力 | 参考后端 | 灵页当前状态 | 建议与优先级 |
|---|---|---|---|
| SQL 独立配置与复用 | OSS_SQL_CONFIG 保存 SQL、类型、绑定参数和数据源，按 sqlId 调用 | SQL 内嵌于接口；没有独立 SQL 资产目录 | 新增应用内 SQL 库、版本、引用关系；接口发布固定 SQL 修订。P1 |
| 多步骤编排 | dealMethod/action/sqlId 组合多个动作 | 支持顺序执行 SQL，但无命名步骤、条件跳过或断言配置 | 增加顺序步骤、条件与断言；默认同库事务。P1 |
| 步骤结果传递 | 查询结果放回 requestMap | 所有 SQL 使用同一份请求参数，缺少步骤输出到后续输入的映射 | 增加只读请求上下文和命名步骤结果。P1。参考实现一次 execSQL 中的参数平铺在循环前完成，不能据此认定它完整支持逐步刷新 |
| 嵌套字段和 Header 映射 | 嵌套请求展开，REST 入口注入 httpHeader | 支持顶层同名绑定；sourceKey 主要是导入来源记录；未作为运行时嵌套路径解析 | 增加 body/query/header/步骤结果的显式映射。P1 |
| 批量处理 | SQLService 的 sqlType=3 分支调用 batchUpdate | 可绑定数组/JSON，也能手写集合 SQL；没有平台级批处理策略及逐项报告 | 新增受限批量步骤，同库全有或全无。P1，排在单次编排之后 |
| 多结果返回及字段映射 | 模板替换、命名结果、#SQL# 子查询组装 | 只自动选择最后一个结果集；一个外壳占位；无多结果字段映射 | 增加对象/列表映射及组合响应，SQL 显式放在步骤里。P1 |
| 多数据源编排 | SQL 配置可选择不同 Spring 数据源；配置中有 Atomikos 项 | 可管理多个 PostgreSQL 数据源，一接口只选一个 | 首期保持单库；后续可先做跨库只读聚合，跨库写另立事务方案。P2；不能仅据注解或配置认定参考项目已保证分布式原子性 |
| XML 及旧调用地址 | XML 转 Map、REST GET/POST、服务名入口和直接 SQL ID 入口 | JSON GET/POST，应用 code + path 调用 | 有旧调用方时增加适配层；XML over HTTP 与 SOAP 协议分开评估。P2 |
| 配置元库 | SQL 从配置表加载 | 已有 ly_* DDL、Flyway、CatalogMigrator；运行中的 Platform 仍读写 JSON 文件，Boot 也调用 Platform.open | 接通真实数据库仓储和事务，不能把建表当成迁移完成。P0 |
| 业务连接池 | NamedParameterJdbcTemplate 配合注入的数据源；配置中有池参数 | 已有 HikariBusinessDataSourcePool，但 Platform.openJdbc 直接创建 JDBC 连接 | 将主执行链路接入连接池，按数据源修订管理生命周期。P0 |
| 发布缓存与多实例一致性 | SQL 配置 Redis 缓存和 reload 接口 | 单进程内存状态 + JSON 文件；无多实例失效机制 | 单实例先用元库和有界本地缓存；多实例时引入版本校验/失效通知。P2 |
| 测试用例资产 | 当前副本未见完整实现 | 有单次测试及发布门禁，无接口用例集和分支覆盖管理 | 保存用例，支持组合断言、批量回归与依赖变更重测。P1 |
| 权限和调用治理 | 当前副本未见完整认证授权链路 | 有 ACL 表设计，未见实际登录、角色权限或调用凭证链路 | 管理登录、应用权限、调用凭证、限流、持久审计。多人或对外部署前 P0；不是参考后端已实现能力 |
| 文档及迁移工具 | 当前副本缺少管理工具 | 有调用说明页面；缺少配置包导入导出、正式 OpenAPI 导出及 OSS 映射导入 | 从已发布契约导出文档，提供受控导入预览。P2 |

## 4. 目标产品与执行模型

### 4.1 两种编辑模式

**脚本模式**保留当前页面和行为。一个接口选择一个数据源，编写一份 SQL 脚本；多结果仍按现有规则选取最后一个结果集。

**流程模式**增加步骤列表。用户可添加“SQL、条件、业务断言、批量 SQL”，选择内嵌 SQL 或固定版本的 SQL 资产，为步骤命名并配置输入与输出。第一版采用顺序列表，不做任意连线的流程画布、并行执行或通用脚本语言。

切换到流程模式时，把旧脚本作为一个完整脚本步骤，保留原有语句顺序和最终结果选择；转换后形成新草稿，须重新测试和发布。SQL 资产允许包含完整脚本，以适配旧接口；批量步骤第一版仅接受单条可可靠统计影响行数的 DML。

### 4.2 请求上下文与参数映射

统一运行时上下文：

```text
request.body      原始 JSON 对象
request.query     解析后的 query 参数
request.headers   显式允许使用的请求头
context           requestId、已验证调用方标识、请求时间
steps.<步骤名>     状态、data、affectedRows、耗时
batch.item        当前批量项，仅批量步骤可访问
batch.index       当前批量项序号
```

映射统一采用 JSON Pointer 路径和类型定义，例如 `{"ref":"/request/body/customer/id"}`，不引入任意表达式执行。每个映射可配置目标参数名、类型、必填、nullable 和缺省值。旧 `sourceKey` 的含义保持兼容，新映射单独建模。

路径缺失与值为 null 分开处理；参数名、来源和作用域显式区分；Header 名称统一大小写处理，日志按敏感项脱敏。调用方身份来自认证上下文，不能由普通 Header 或 body 冒充。第一版不做数组通配展开；数组整体绑定继续沿用现有能力，逐项处理由批量步骤负责。

### 4.3 条件和步骤输出

条件支持 eq、ne、gt、gte、lt、lte、exists、notNull、and、or。判断使用有类型的比较，不把所有内容转换为字符串。条件不满足可选择“跳过”或“以业务错误终止”；终止会回滚同库写入。缺字段的处理规则在保存和测试时可见。

步骤只能引用此前已完成的步骤结果；保存时拒绝前向引用、循环引用和重复名称。被跳过的步骤保留 skipped 状态，下游引用必须有显式的缺省处理，否则失败回滚。SQL 查询定义 one/many 输出约定；新增 one 模式超过一行报错，旧脚本模式 object 继续保留取首行行为。

### 4.4 示例

以下是拟新增配置结构示例，不是当前可调用 API：

```json
{
  "mode": "workflow",
  "schemaVersion": 1,
  "transactionMode": "singleDatasource",
  "steps": [
    {
      "name": "customer",
      "type": "sql",
      "sqlAssetCode": "customer_by_id",
      "sqlRevision": 3,
      "output": "one",
      "bindings": {
        "customer_id": {"ref": "/request/body/customer/id"}
      }
    },
    {
      "name": "require_customer",
      "type": "assert",
      "condition": {"op": "notNull", "value": {"ref": "/steps/customer/data"}},
      "errorCode": "CUSTOMER_NOT_FOUND",
      "errorMessage": "客户不存在"
    },
    {
      "name": "orders",
      "type": "sql",
      "sqlAssetCode": "orders_by_customer",
      "sqlRevision": 2,
      "output": "many",
      "bindings": {
        "customer_id": {"ref": "/steps/customer/data/id"}
      }
    }
  ],
  "responseMapping": {
    "code": {"literal": "0000"},
    "data": {
      "customer": {"ref": "/steps/customer/data"},
      "orders": {"ref": "/steps/orders/data"}
    }
  }
}
```

流程响应映射使用 literal/ref/对象/数组四类节点，支持字段选择、重命名和受控格式转换。旧 responseTemplate 继续走现有解析器；不把新的多来源映射混入旧的单占位语法。映射只转换已有结果，不触发数据库调用。

## 5. 执行、事务和发布的约束

1. **事务由整个调用管理。** 当前 ScriptExecutor 会 begin、commit/rollback、close；流程引擎不能简单逐步调用它，否则会变成每一步各自提交。抽取不负责事务结束的语句执行单元，由最外层事务协调器管理完整调用，脚本模式也复用该单元。
2. **同库是第一版硬约束。** SQL 资产引用不同数据源时保存或发布拒绝，不能执行到一半才发现。后续跨库只读不保证数据库间一致快照；跨库写需独立确定 XA、补偿或幂等策略。
3. **同时设置单步和全流程上限。** 保留现有 SQL 超时/返回行数/影响行数限制，新增总耗时、最大步骤数、累计写入行数、结果总字节数；批量再加最大批次数。总耗时包括取连接和映射，不只对每条 SQL 重新计时。
4. **测试语义一致。** 测试使用正式版本的执行规则，在隔离测试数据源上覆盖写入和批量场景。普通事务回滚不能撤销序列消耗或数据库函数产生的外部副作用，页面和验收不能承诺这些也能回滚。
5. **响应映射先于提交。** 当前正式路径在 ScriptExecutor 提交后才调用 ResponseRenderer。增加复杂映射时，应在事务内完成结果校验及有界序列化，再提交，防止确定性的映射错误出现在写入提交之后。提交成功后的网络发送失败不可能靠回滚撤销，保留 requestId 与实际事务状态，不自动重试。
6. **所有依赖冻结到发布修订。** 发布快照包含 SQL 修订、参数映射、步骤、返回映射、限制、响应编码和数据源修订引用。修改共享 SQL 不自动影响已发布接口；页面提示受影响接口，由接口显式升级后重测发布。
7. **数据源版本可追溯。** 当前快照保存 datasourceId，运行时取当前生效连接配置；目标增加明确的 datasourceRevisionId。连接配置变更形成新修订，凭证引用与凭证轮换单独管理，不把明文凭证复制进快照。
8. **生产权限不受测试结果替代。** 管理操作按应用角色授权，调用凭证按应用/接口授权。测试通过代表配置可发布，不代表调用方有权调用。

建议初始限制设为可配置值：流程最多 20 个步骤、批量最多 500 项、单次组合响应最多 1 MiB。它们是待业务样例验证的产品默认值，不是当前容量测试结论；不得默默截断成功结果。

## 6. 后端、数据模型与页面改造

### 6.1 后端职责

| 单元 | 职责 | 建议落点 |
|---|---|---|
| 配置仓储 | 应用、数据源修订、接口修订、发布与路由的事务读写 | 新建 `server/src/main/java/com/lingye/server/catalog/`；改造 Platform 持久化边界 |
| SQL 资产 | 版本、参数定义、应用内引用、影响分析 | 新建 `server/src/main/java/com/lingye/server/sqlasset/` |
| 上下文与映射 | 路径取值、类型校验、请求/步骤/批量作用域 | 新建 `server/src/main/java/com/lingye/server/workflow/`，复用 ParamBinder 的类型规则 |
| 流程编译与执行 | 校验步骤依赖、条件、预算、执行结果 | 同上；对 ScriptExecutor 做事务边界抽取 |
| 响应映射 | 多结果组合、字段映射、输出校验 | 新建 `server/src/main/java/com/lingye/server/response/`，保留旧 ResponseRenderer |
| 发布服务 | 固定依赖、绑定测试证据、原子切换路由 | 新建 `server/src/main/java/com/lingye/server/release/` |
| 访问控制 | 管理权限、调用凭证、限流、审计主体 | 新建 `server/src/main/java/com/lingye/server/security/` |

优先沿着上述边界拆出新增能力，逐步减小 Platform 的职责。接通 Boot 主入口后，旧 Main 保留为过渡兼容入口；切换期间只能有一个管理写入入口。

### 6.2 元数据

复用 V1 已有的应用、数据源修订、接口修订、测试记录、发布、路由、调用与审计表。使用新增 Flyway 迁移，不修改已执行的 V1。

- 新增 `ly_sql_asset`、`ly_sql_asset_revision`：应用内唯一 code、不可变 SQL 版本、参数契约、数据源引用和状态。
- 扩展 `ly_endpoint_revision`：`mode`、`workflow_schema_version`、`workflow_json`、`response_encoding`；复用已有 `output_mapping_json` 表达新增映射。
- 新增 `ly_endpoint_sql_ref`：记录接口修订到 SQL 资产修订的依赖，支持影响查询和删除保护。
- 新增 `ly_test_case`：按接口保存测试输入、场景标签、预期响应和事务结果；实际执行记录继续写 `ly_test_run`。包含写操作的样例在隔离环境执行。
- 新增 `ly_invoke_step_log`：调用 ID、步骤名、结果状态、耗时、行数和错误摘要；不默认记录完整请求或结果。
- 复用 `ly_principal`、`ly_app_acl`；补充调用凭证的哈希、作用域、过期和撤销信息，凭证只在创建时展示。

数据库唯一约束、外键及事务必须保证修订属于正确接口/数据源、路由指向有效发布。同一 rowVersion 更新只允许一个成功；新管理契约强制携带版本号，旧调用方通过明确的兼容入口过渡。

### 6.3 页面

- 新增应用内“SQL 库”：搜索、编辑、测试、版本、被哪些接口引用。
- 接口编辑页新增模式切换；流程模式显示步骤列表、绑定配置和条件，提供复制/排序及依赖错误提示。
- 参数面板新增来源与路径；保留现有 JSON 导入、表单测试、类型和默认值设置。
- 响应区域新增“返回映射”，可从步骤结果选择字段并即时预览；现有响应外壳继续可用。
- 测试区域展示步骤执行顺序、成功/跳过/失败、输入映射摘要、输出、耗时和事务状态。
- 新增用例页签；版本页展示完整依赖版本和差异；调用记录支持展开步骤明细。
- 管理页增加成员/角色、调用凭证；外部调用文档仅展示已发布契约。

首批改动重点落在 `frontend/src/views/EditorView.vue`、`components/editor/ParameterPanel.vue`、`components/editor/ResultPanel.vue`、`types.ts`、`api/client.ts` 和 `router.ts`，新增面板独立成组件。

## 7. 分阶段交付与验收

下面是方案级工作包；执行时分别细化为数据库、执行引擎、页面和兼容迁移的施工计划。每个工作包在隔离环境独立验收后再合入，不在本次方案交付中启动改造或提交 Git。

### 阶段 A 运行底座与兼容基线

- [x] A1 固化现有 GET/POST、默认值、数组/JSON、空结果、RETURNING、发布快照、保存冲突与历史恢复的契约样例。复用现有测试并补迁移前后响应对照。
- [x] A2 通过仓储边界接通 PostgreSQL 元库；发布记录、修订及路由在同一事务变更，读取不再依赖进程内文件副本。完善数据源修订引用。
- [x] A3 将主执行链路接入现有 Hikari 池，覆盖连接获取超时、归还连接时的事务/会话状态清理、修订更新后旧池排空。
- [x] A4 改造迁移器，建立独立目标库预演、幂等导入、差异报告与回切步骤。

文件边界：`Platform.java`、`PlatformConfiguration.java`、`BusinessPoolConfiguration.java`、`HikariBusinessDataSourcePool.java`、`CatalogMigrator.java`、新增 catalog 仓储及 `V2__catalog_runtime.sql`。

验收：重启后配置和历史一致；两个管理请求用同一版本号更新只有一个成功；独立进程读取相同配置版本；失败发布不能产生半条路由；连接用完及时释放；迁移保留草稿与已发布差异、响应编码、结果码和历史修订；旧接口黄金样例响应一致。

多人共享或对外部署前，在此阶段同时完成最小管理登录与应用授权、调用凭证校验；仅本机功能开发可先推进阶段 B。

### 阶段 B 同库配置能力 最小产品闭环

- [x] B1 增加应用内 SQL 资产、不可变版本和引用管理；支持内嵌脚本升级为资产的新草稿，删除已引用修订时阻止操作。
- [x] B2 增加上下文、路径映射、命名 SQL 步骤、条件和断言；抽取语句执行与调用级事务管理，第一版全部步骤绑定一个数据源。
- [x] B3 增加多结果响应映射、类型保留和提交前响应校验；将完整步骤依赖纳入配置指纹与发布快照。
- [x] B4 完成 SQL 库、步骤列表、映射编辑和逐步测试结果的前端闭环。

文件边界：新增 sqlasset/workflow/response/release 包；修改 `ScriptExecutor.java`、`SqlSession.java`、`JdbcSqlSession.java`、`ParamBinder.java`、`Platform.java`；新增 `V3__sql_assets_and_workflows.sql`；新增 `SqlAssetsView.vue`、`WorkflowPanel.vue`、`BindingPanel.vue`、`ResponseMappingPanel.vue`。

验收：请求嵌套字段可映射为 SQL 参数；第一步输出可用于第三步；不满足条件的步骤不执行；断言失败时前序写入回滚；重复步骤名、前向引用、跨数据源配置在执行前拒绝；映射类型和数组结构不丢失；修改共享 SQL 不改变已发布响应；旧脚本模式继续通过原有契约测试。

### 阶段 C 批量 用例与治理

- [ ] C1 新增受限批量 SQL 步骤，限制批次大小、累计影响行数和总耗时；明确空数组为零项成功；第 N 项失败返回定位并整体回滚。
- [ ] C2 保存测试用例和预期结果，发布绑定完整配置指纹及用例集版本；覆盖条件真假、空结果、边界值和批量失败，禁止只测到一个跳过写入的分支就认定全部配置已验证。
- [ ] C3 完善角色权限、调用凭证、限流、持久审计和步骤调用记录；每次发布、回退、下线都记录操作者。
- [ ] C4 将当前页面文档扩展为按发布快照生成的 OpenAPI 文档，并提供脱敏配置导出。

文件边界：新增 `workflow/BatchExecutor.java`、`testcase/`、`security/`、`observability/`；新增 `V4__test_cases_and_governance.sql`；页面新增 `TestCasesPanel.vue`、`AccessControlView.vue`，扩展调用记录。

验收：批次中间失败数据库无部分写入；unknown 状态不自动重试；跨应用无权访问或修改配置；撤销凭证后新请求被拒绝；限流返回明确状态且不触发 SQL；日志含发布版本、requestId 和步骤，不泄露凭证；导出的文档只包含已发布参数与返回定义。

针对正式批量写入增加幂等方案设计：幂等键包含调用方、接口和请求指纹，并在业务数据库的同一事务内保存执行标记或使用业务唯一键。单独在元库/Redis 记成功不能保证跨库故障时的写入幂等；只有具备这类一致性保障后才支持可靠的结果重放。

### 阶段 D 有需求再开启的兼容扩展

- [ ] D1 增加 OSS 配置包导入预览：SQL ID、类型、绑定参数、数据源、服务动作和模板映射为灵页草稿；报告不能自动迁移的项，不默认发布。
- [ ] D2 需要保留旧调用方时，增加 serviceName 地址别名和 XML over HTTP 适配器，显式配置编码、空值、重复元素规则。SOAP/WSDL 独立立项。
- [ ] D3 需要跨库查询时，先支持只读聚合并标注一致性边界；跨库写、异构数据库单独评估。
- [ ] D4 部署多个实例时，增加不可变修订缓存与路由版本失效；元库作为最终来源。失效通知丢失通过版本核验纠正，元库或授权状态不可确认时按约定拒绝写调用。

验收：导入保留旧 ID 对照且可重复预演；未知替换规则、缺失配置与模板依赖都在报告中；旧路由适配经过同一认证授权和发布快照校验；跨库查询失败不伪装整体成功；下线及凭证撤销满足明确的一致性时限。

## 8. 迁移与回切

当前 `CatalogMigrator.run` 在导入前执行 clearMeta，对配置和日志表执行 DELETE；它还基于当前 endpoint 字段构建迁移快照，不能完整保留最新模型中的 publishedSnapshot、revisionHistory 和 responseEncoding。必须先改造工具，再迁移实际配置。

1. 备份 `data/`、主密钥、配置、历史及调用记录，记录校验和和权限；凭证不进入报告正文。
2. 在新建的隔离元库上运行预演，逐项统计应用、数据源、草稿、发布快照、历史和引用；未知字段显式报错或记录保留规则。
3. 导入应使用稳定 ID、迁移版本和指纹，重复执行不能覆盖新版本，也不能默认清空目标表。对非空目标库冲突给出清单并停止。
4. 在隔离业务数据副本上执行契约样例。对 SELECT 函数也检查副作用；写接口不得向实际业务库双发验证。
5. 未有有效测试证据的迁移配置不伪造 passed。草稿导入后按新运行链路重测；既有发布快照单独验证后再切换。缺少测试输入的接口继续留在旧运行入口，不能自动启用。
6. 切换前冻结管理写入并完成最终导出和导入，确认无差异；停止旧的管理写入入口，再把本地代理/服务入口切到新运行时。
7. 观察期间保持配置写入冻结，便于回切。若新环境已经产生配置更新，必须先导出并转换这些更新再回切；不能直接恢复旧目录覆盖新变更。
8. 业务写入不随配置回切撤销；调用过程中先等待在途请求完成，记录未知结果并人工核对，不重放写请求。

## 9. 验收矩阵与执行命令

| 主题 | 必测场景 |
|---|---|
| 参数 | 顶层兼容、嵌套路径缺失、显式 null、默认值、数组类型错误、Header 白名单、调用方身份不可伪造 |
| 编排 | 顺序执行、结果传递、条件真/假、断言中止、跳过结果引用、循环及前向引用拒绝 |
| 事务 | 步骤 N 失败回滚 N-1、响应映射失败回滚、超时不重试、提交不确定、批量中间项失败、累计行数超限 |
| 发布 | 未测拒绝、依赖版本变化失效、共享 SQL 改动不污染线上、旧快照恢复为新草稿、并发发布不产生混合依赖 |
| 存储 | 崩溃重启、并发更新冲突、重复导入幂等、草稿与线上分离、迁移失败回滚、目标非空保护 |
| 页面 | 配置保存与重载一致、映射错误定位、步骤顺序变化后的依赖提示、未保存输入保留、前后端版本一致 |
| 治理 | 越权拒绝、凭证撤销、限流、审计持久化、日志脱敏、导出不含凭证 |

后续实施复用当前测试：`ScriptExecutorTest`、`AffectedRowsGuardTest`、`UnknownTransactionTest`、`ParameterContractTest`、`StructuredParamPgTest`、`OptimisticLockAndRollbackTest`、`ProofConcurrencyTest` 和前端 workflow/publishedState/publishedContract 测试。新增测试放在对应功能包；数据库测试复用 `server/src/test/java/com/lingye/server/support/IsolatedPostgres.java`，不使用现有演示业务库做破坏性验证。

后端回归命令（在 `/Users/yangyikang/lp/lingye/server`）：

```sh
LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn test
```

前端回归及构建（在 `/Users/yangyikang/lp/lingye/frontend`）：

```sh
npm test
npm run build
```

预期全部成功；保留 PG12 兼容要求时增加独立 PG12 集成矩阵，不能以 PG16 通过替代。实际任务完成后报告测试数量、失败项和未覆盖范围。

## 10. 参考实现的取舍

采用独立 SQL 配置、命名动作、条件执行、显式参数绑定、批量处理和模板映射的业务思路。以下实现方式不作为灵页的迁移目标：

- `{param}` 直接替换 SQL 文本：常规值统一预编译绑定；动态排序或标识符采用服务端白名单，禁止请求值直接变成 SQL。
- 返回数据里的 `#SQL#` 自动触发查询：显式改为步骤或集合查询，避免模板隐藏数据库访问和无限递归。
- `action0/sqlIdX/dealMethod` 字符串协议：转换为有版本的结构化配置，校验依赖与类型。
- 普通 set 充当带过期时间的互斥锁：参考 CacheService 的非空 TTL 分支实际使用 set；灵页依赖数据库事务与版本控制，未来加锁需明确原子性和租约。
- 直接调用任意 SQL ID 的开放接口：通过已发布接口和调用权限访问 SQL 资产；不把资产 ID 当作权限。
- 因出现 Groovy 导入、Atomikos 配置或 soap 包名就增加对应能力：以真实业务需求、运行链路和验收证据决定。

## 11. 代码证据索引

灵页根目录：`/Users/yangyikang/lp/lingye`。参考根目录：`/Users/yangyikang/lp/oss-service-interface`。

| 判断 | 证据 |
|---|---|
| SQL 配置表与字段 | 参考 `src/main/java/com/iwhalecloud/interfaces/common/dao/CommonDAO.java` 的 loadSQL |
| SQL 执行类型与批量 | 参考 `src/main/java/com/iwhalecloud/services/rest/SQLService.java` |
| 动作、条件、参数展开与模板 | 参考 `CommonServiceManager.java`；`CommonHelper.java` 的 buildSQL、processingParams、checkActionCondition、doMap、doObject |
| 参考服务/模板读取尚有空实现 | 参考 `services/soap/CommonService.java` 与 `CommonServiceManager.java` 的空 serviceCfgMap/templateConfig |
| 元库和池未接主链路 | 灵页 `bootstrap/PlatformConfiguration.java`；`Platform.open` / openJdbc / load / save；`bootstrap/BusinessPoolConfiguration.java` |
| 参数支持及边界 | 灵页 `engine/ParamBinder.java` 的 bind、typed、payloadFromQuery；`frontend/src/components/editor/ParameterPanel.vue` |
| 事务和最后结果集 | 灵页 `sql/ScriptExecutor.java`、`sql/ResultSelector.java` |
| 返回外壳一个占位 | 灵页 `contract/ResponseRenderer.java` 的 requirePlaceholder |
| 修订回退和乐观锁已存在 | 灵页 `Platform.updateEndpoint` / rollback / listRevisions；`contract/OptimisticLockAndRollbackTest.java`；`EditorView.vue` |
| 数据源未固定到发布修订 | 灵页 `PublishedSnapshot.datasourceId` 与 openInvoke 中 sourceSnapshot 调用 |
| 迁移工具需要改造 | 灵页 `migrate/CatalogMigrator.java` 的 clearMeta、buildSnapshot；`V1__lingye_meta_schema.sql` |

建议批准的首轮范围为阶段 A 与 B，并用一个包含条件判断、前后步骤传参和组合响应的真实接口作为端到端验收样例。批量和完整治理按阶段 C 推进；对外开放之前完成权限门槛。跨库写、XML、旧协议导入和多实例缓存分别按实际调用方需求立项。


2026-10-12：阶段 A、B 已完成本机实施与验收，见 [实施记录](../../改造/2026-10-12-阶段AB实施.md)。阶段 C、D 保持待办。
