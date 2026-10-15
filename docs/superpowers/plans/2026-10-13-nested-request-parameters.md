# 嵌套请求参数映射实施计划

> 2026-10-15 状态核对：已实现并合入 main，A01–A20 验收通过；正文“前端尚未执行”及未勾选为历史清单。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

> **For agentic workers:** 使用 executing-plans 按任务执行；Grok 负责后端，Antigravity 负责前端，Codex 负责独立验收。不要代替另一方修改产品代码，不提交当前工作区。

**Goal:** POST 请求 `{"data":{"state":"X"}}` 可通过显式参数映射绑定现有 SQL `:state`，测试、正式调用、文档和发布版本行为一致。

**Architecture:** 参数契约新增可选 `requestPath`，与 SQL 参数名 `name` 分开。未设置路径时保持按 name 读取顶层字段；配置路径后仅从该路径读取。复用现有参数类型校验和预编译绑定，不自动剥离 data，不重新解释 sourceKey。

**Tech Stack:** Java 21 / Jackson / JUnit、PostgreSQL 元库、Vue 3 / TypeScript / Vitest。

## 1. 现状与边界

2026-10-13 源码检查：
- `server/src/main/java/com/lingye/server/engine/ParamBinder.java` 的 bind 使用 source.containsKey(param.name())，只取顶层。
- `frontend/src/json/params.ts` 的 parseExample 将对象导入为 JSONB，validatePayload 按顶层名字校验。
- `frontend/src/components/editor/TestPayloadPanel.vue` 的表单读写也按顶层名字处理。
- `frontend/src/publishedContract.ts` 的 contractPayload 将示例按顶层名字补齐，须一并修改。
- sourceKey 当前属于来源信息；SQL 更新和改名会重置它。不能直接把它改作运行时路径，否则旧配置会改变行为。
- 默认运行入口为 Main → ContractServer → Platform。不能只改旧 ApiService/JsonParams 后就宣称页面支持。
- 当前工作区有其他未提交功能（发布修订保护、测试输入持久化等）；本次文档不覆盖这些代码。

本轮支持脚本模式 POST JSON 对象路径。保持 GET 查询参数、既有 JSON/JSONB/数组参数、流程 inputMapping 的原行为。流程步骤不开放 requestPath；若收到非空路径，明确拒绝，不能静默丢弃。将来要支持流程请求路径另行扩展其入参映射契约。

## 2. 前后端共同契约（先冻结）

请求参数定义：

```json
{
  "sourceKey": "state",
  "name": "state",
  "requestPath": "data.state",
  "type": "string",
  "required": true,
  "nullable": false,
  "hasDefault": false,
  "exampleValue": "X"
}
```

SQL 保持：

```sql
SELECT staff_id, staff_name, staff_code, email, phone, address,
       created_date, state, state_date
FROM bfm_staff
WHERE state = :state
```

实际 HTTP Body：

```json
{"data":{"state":"X"}}
```

测试管理接口的执行请求继续使用现有外层字段，业务请求放在 `payload` 中：`{"payload":{"data":{"state":"X"}}}`；正式接口直接接收业务 Body，不能额外包 payload 或自动去掉 data。

| 项目 | 约定 |
| --- | --- |
| name | SQL 绑定名，沿用现有命名规则；不允许改成 data.state |
| requestPath | string 或 null；未传/null/空白归一为未配置，按 name 取顶层；非字符串拒绝 |
| 非空路径 | trim 后使用点分对象键，每段 `[A-Za-z_][A-Za-z0-9_]{0,62}`，最多 32 段、总长 1024；大小写敏感 |
| 不支持语法 | `$`、`[]`、数组下标、通配符、空段、表达式、含点的字面键名；保存时明确报错 |
| 路径查找 | 只读对象自身键；不得遍历原型链。允许多个不同 SQL 参数读取同一路径 |
| 缺失 | 任一对象键缺失视为 missing；沿用 required/default 规则 |
| 显式 null | 叶子 null 由 nullable 决定，不启用 default |
| 错误父节点 | 路径未结束时遇到 null、数组或标量，报请求结构错误，即使可选/有默认值也不能掩盖 |
| 类型判断 | 只校验提取后的叶子；如 string 收到数字 1 必须报错 |
| 无回退 | 配置 data.state 后，即使顶层存在 state 也不得读取它 |
| 错误定位 | 参数错误沿用 field=name，消息包含 requestPath；定义错误定位 params 对应行/字段，沿用现有错误响应格式 |
| GET | 任何非空 requestPath 拒绝，前端切换 GET 展示错误并阻止保存，不静默清除 |
| 安全绑定 | 提取值交给现有类型化参数绑定，禁止字符串拼 SQL |
| 发布 | requestPath 属于契约，修改后需重新测试发布；不能借 testInput 保存跳过修订保护 |

旧记录缺省路径和 null/空路径在配置指纹中须语义一致，避免只读旧数据或仅保存测试输入就制造新修订、失去测试资格。显式 `state` 与未配置可保留不同定义，但取值均来自顶层。

## 3. Grok 后端任务

文件（均相对仓库根目录）：
- 新增 `server/src/main/java/com/lingye/server/engine/RequestPath.java`：路径规范化、语法验证、保留 present 标志的查找。
- 修改 `server/src/main/java/com/lingye/server/engine/ParamBinder.java`：按路径提取后走既有校验。
- 修改 `server/src/main/java/com/lingye/server/contract/Platform.java`：Param、解析、规范化、快照/指纹/历史/详情。
- 修改 `server/src/main/java/com/lingye/server/sql/ParameterPolicy.java`：GET 范围检查。
- 检查 `server/src/main/java/com/lingye/server/workflow/WorkflowEngine.java`、`server/src/main/java/com/lingye/server/sqlasset/SqlAssetLibrary.java`：共享构造器兼容，流程/资产步骤不允许不支持的路径。
- 检查 `server/src/main/java/com/lingye/server/store/PostgresCatalogRepository.java`：现有 params_json/runtime_json 保存和重开；预计无需新列，不能未经验证下结论。
- 测试：扩展 `server/src/test/java/com/lingye/server/engine/ParamBinderTest.java`；新增 `server/src/test/java/com/lingye/server/contract/NestedRequestPathTest.java`。

- [x] B1：先为第 5 节矩阵编写绑定失败测试，确认原实现无法取到 data.state。
- [x] B2：Param 新增 requestPath，并保留既有 4 参数、10 参数构造重载（委托新构造，路径 null），避免破坏现有测试和流程。所有反序列化入口都需处理该字段。
- [x] B3：实现查找与绑定。以下为算法约束，present=false 与 value=null 不得合并：

```text
segments = requestPath 未配置 ? [name] : validatedSplit(requestPath)
cursor = payload
for key in segments:
  cursor 必须是对象，否则抛结构错误
  cursor 不含 key → 返回 Lookup(false, null)
  cursor = cursor[key]
返回 Lookup(true, cursor)

lookup = resolve(payload, param)
!lookup.present → 沿用默认值/必填逻辑
lookup.present → 使用 lookup.value；null 沿用 nullable 逻辑
values[param.name] = 既有 typed(param, value)
```

- [x] B4：保存、详情、SQL analyze、草稿测试、正式 publishedSnapshot、历史回退、导出/加载统一保留字段。规范化空路径，不改旧请求的 sourceKey 行为。发布后草稿修改路径不能影响线上。
- [x] B5：用独立 PG 和常量 SQL 做测试→发布→正式调用→重开仓储测试；旧版本升级读取不应自动变更修订。覆盖 sourceKey 与 name 不同的旧记录仍按 name 绑定。
- [x] B6：运行定向与完整测试，填写后端回执（文件清单、命令、结果、未解决项、契约示例）：`docs/改造/2026-10-13-嵌套请求参数-Grok后端回执.md`。

```sh
LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -q -f server/pom.xml -Dtest=ParamBinderTest,NestedRequestPathTest test
LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -q -f server/pom.xml test
```

期望所有测试通过；PG 测试跳过不能算持久化和正式调用验收通过。

## 4. Antigravity 前端任务

文件：
- `frontend/src/types.ts`：ParamRow 增加 `requestPath?: string | null`。
- 新增 `frontend/src/json/requestPath.ts`、`requestPath.test.ts`：统一解析、读取、赋值/省略叶子、构建样例。
- `frontend/src/components/editor/ParameterPanel.vue`：独立请求路径配置、行错误、导入预览。
- `frontend/src/json/params.ts`、`params.test.ts`：路径校验、嵌套字段导入候选、payload 验证。
- `frontend/src/components/editor/TestPayloadPanel.vue`：表单/JSON 切换、输入、null、省略操作按路径读写。
- `frontend/src/workflow.ts` 及对应测试：applyExampleImport、fillExampleValues 保留映射。
- `frontend/src/views/EditorView.vue`：SQL 更新/同步、保存、刷新回填、参数合并保留路径。
- `frontend/src/publishedContract.ts`、`publishedContract.test.ts`、`frontend/src/publishedState.ts`、`publishedState.test.ts`：发布样例与契约状态；检查 `frontend/src/api/client.ts` 不丢字段。

- [ ] F1：先写纯函数失败测试：读取 data.state=X；构建嵌套样例；路径更新保留 data.other；旧 flat 请求照常；错误父节点不被覆盖。
- [ ] F2：参数表把 name 明确为「SQL 参数名」，增加「请求取值路径」输入框，空值提示「默认读取同名顶层字段」。本例一行展示 `:state ← data.state`，类型文本、必填。改 SQL 参数名不得覆盖已填 requestPath。
- [ ] F3：JSON 导入保留「对象整体作为 JSONB」能力，并提供「展开对象字段映射」选择与预览。本例展开候选是 name=state、requestPath=data.state、type=string，不生成多余 data 参数。现有 state 行可以显式确认应用路径，不自动覆盖其类型/默认值/必填规则。同叶名（如 data.state 和 filter.state）提示重名，要求指定不同 SQL 名；禁止静默合并。数组保持整体，不展开索引。null 类型仍需用户确认。取消预览不修改配置。
- [ ] F4：所有测试预校验、表单读写、填充示例走公共 helper。读写只访问自身键，用 defineProperty 或等效方式安全处理 __proto__ 等键，不能触发原型 setter。省略叶子保留兄弟字段；父节点结构冲突时显示错误，不替用户覆盖。重叠路径如 data 和 data.state 可读取，但表单/示例写入冲突必须明确显示，不能静默覆盖。JSON 编辑允许用户直接提交合法的原始对象。
- [ ] F5：从 SQL 更新参数、自动同步、导入合并、保存刷新均保留 requestPath。testInput.payload 保存完整嵌套 Body；不能把提取后的平铺参数替代原始输入。
- [ ] F6：发布调用示例、复制报文、接口文档展示路径；示例依据 publishedContract 构建，不能引用未发布草稿。只配置 exampleValue=X 也应生成 data.state=X。已有样例路径冲突时明确提示修正示例，不输出错误结构。检查当前 UI 所有样例消费者。
- [ ] F7：路径变更参与配置 dirty/修订状态；仅编辑测试输入保持既有规则。GET/流程不开放路径输入，已有路径切换到不支持模式时阻止保存并解释。
- [ ] F8：执行测试与构建后写回执 `docs/设计/2026-10-13-嵌套请求参数-Antigravity前端回执.md`，附界面截图、测试结果、实际接口保存/读取结果。

```sh
npm --prefix frontend test
npm --prefix frontend run build
```

期望 Vitest 和 vue-tsc/Vite 均成功；仅 mock 测试通过不能替代与 Grok 后端联调。

## 5. Codex 独立验收矩阵（当前全部待执行）

使用隔离接口和 `SELECT CAST(:state AS text) AS state`，不改现有 qryStaff 发布状态，不向业务表写数据。

| 编号 | 操作/输入 | 预期 |
| --- | --- | --- |
| A01 | path=data.state，Body={data:{state:"X"}} | 测试与正式调用返回 state=X |
| A02 | 旧配置无路径，Body={state:"X"} | 保持成功；旧 sourceKey 不改变取值 |
| A03 | 有路径，Body={state:"Y",data:{state:"X"}} | 取 X，不受顶层 Y 影响 |
| A04 | 有路径，Body={state:"X"} / {data:{}} / {} | 必填缺失，错误标识 state 并说明 data.state |
| A05 | {data:{state:null}} | nullable=false 拒绝；true 接受；不使用 default |
| A06 | {data:null} / {data:[]} / {data:"X"} | 结构错误，不使用默认值 |
| A07 | 缺叶子，可选且默认值 D | 绑定 D；可选可空无默认则 null |
| A08 | {data:{state:1}}，string 声明 | 类型错误；false、0、空串不误判为缺失 |
| A09 | 路径 data..state / $.data.state / data[0].state / 非字符串 / 超限 | 定义校验失败；GET 非空路径也拒绝 |
| A10 | JSON 导入、SQL 更新、改 SQL 名、保存、刷新 | 映射不被重置；重名候选需用户处理 |
| A11 | 表单改值/null/省略，含 data.other | JSON 结构正确，兄弟字段保留，切换视图一致 |
| A12 | 保存完整 testInput 后重新打开 | 恢复嵌套输入；仅改测试值不改变契约修订 |
| A13 | 测试通过后修改 requestPath | 旧测试资格失效，重新测试才可发布 |
| A14 | 发布 data.state 后草稿改 filter.state | 正式调用、文档仍用已发布 data.state；重新发布后才切换 |
| A15 | 重启/重开元库、历史版本回退 | 路径、旧版语义和发布版本正确保留 |
| A16 | jsonb/array 旧参数、GET、流程既有用例 | 无回归；流程不支持字段不静默丢弃 |
| A17 | state 值含单引号/SQL 片段 | 作为普通字符串返回，无 SQL 拼接执行 |
| A18 | 嵌套自身键/原型名、重叠路径写冲突 | 不读原型、不污染对象；冲突清晰提示 |
| A19 | 旧记录升级读取、空/null路径归一化 | 不凭空创建修订或改变已有发布状态 |
| A20 | 仅 exampleValue、已发布请求样例 | 生成 data.state=X，复制报文可直接正式调用 |

验收顺序：两方回执 → 审查 diff → 独立跑自动化 → 浏览器全流程 → 隔离 HTTP/PG 验证 → 记录通过/失败与证据。
最终报告：`docs/改造/2026-10-13-嵌套请求参数验收.md`。失败项退回对应负责人，复验通过前不标为完成。

## 6. 交接顺序与完成定义

1. Grok 和 Antigravity 按第 2 节同一字段契约开发；双方可并行，遇契约调整先更新此文档并通知对方。
2. Grok 交付可运行后端、后端回执；Antigravity 对接实际后端后交前端回执。
3. Codex 独立验收，给出逐项结果，不以开发者自测代替验收。
4. 当前状态：后端 B1–B6 已由 Grok 实现，回执见 `docs/改造/2026-10-13-嵌套请求参数-Grok后端回执.md`。前端 F1–F8 与第 5 节验收尚未执行。不得把后端自测当成验收通过。
