# 对话式 SQL Agent 实施计划

> 2026-10-15 状态核对：对话版及后续整改已交付；Task 6 未完成专项继续保留，真实模型已部分验证。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox syntax for tracking. 前端源代码必须由实际 agy CLI 编写；Codex 负责后端、合同、集成和验收。不要把普通子代理命名为 agy 来替代 CLI。

**Goal:** 将当前表单式 SQL Agent 改为可在弹窗内选表、读取真实结构、粘贴请求／返回 JSON、通过对话生成和修改 SQL 配置的助手，再由用户回填工作台、测试并发布。

**Architecture:** 复用已运行的独立公共 Agent 服务和模型管理台。工作台后端负责真实结构、上下文及版本校验，公共 SQL 能力负责受限生成；聊天界面复用既有任务轮询、澄清、提案校验和五字段回填。扩展输入，不建立另一套 SQL 执行器或永久聊天服务。

**Tech Stack:** Java 21、现有 Spring Boot／legacy HTTP 接入、PostgreSQL、JSqlParser、Vue 3、TypeScript、JUnit、Vitest；依赖版本沿用仓库。

---

## 0. 状态、基线及阅读顺序

**本文件状态：对话版已实现、合入 main 并更新本机；后续整改也已交付，专项未完成项见 Task 6。** 记录日期：2026-10-15。初始基线为 `8661731`；当时实施工作树 `/Users/yangyikang/.codex/worktrees/shared-agent-phase1/lingye`，分支 `codex/sql-agent-conversation`。工作记录见 [本轮工作记录](../../改造/2026-10-15-SQL-Agent对话改版工作记录.md)。

当前后端 `d424608`、`a166423` 已提交；实际 agy 完成前端并正常交付。最终前端 460 项、公共 143 项、后端 339 项测试通过，构建及 13 组 HTTP、10 + 6 项浏览器验证通过。已合入 main 并通过 launchd 更新本机验收服务，临时 QA 进程已清理；以上是对话初版的验收数字；后续工作记录已追加未保存草稿、JSON 修复以及两轮真实模型有限验证，当前摘要见项目现状。

### 本轮最新设计（覆盖下文旧三栏描述）

- 用户确认采用 [精简对话版设计](../../设计/2026-10-15-SQL-Agent-精简对话版设计.png)。默认不展示表结构，选完表可收起管理区；顶部保留已选表摘要和“管理数据表”，按需展开真实结构。这里仅改变界面展示，不限制后端读取真实结构。
- 默认两栏：左侧对话、请求／返回 JSON 与追问；右侧只展示 SQL、静态校验状态及复制，不再展示参数／响应／差异页签。
- 右侧两个独立操作：“应用到草稿”调用既有 validate 并原子回填五字段；“前往测试工作台”仅导航，不隐式应用、保存或执行。存在尚未应用的当前提案时，测试入口提示先应用，避免测试旧 SQL。已应用后允许跳转，仍由用户点击测试。
- 保留撤销和必要诊断；参数／响应仍由后端生成并随五字段补丁应用，预览精简不意味着丢弃契约数据。
- 生图为布局参考，实际文案、状态和内容必须由真实任务驱动；不硬编码图中的员工案例或成功状态。

历史记录：以下为写计划、尚未启动实施时的只读核对，不代表当前状态：
- 主仓库 /Users/yangyikang/lp/lingye，分支 main，HEAD 为 8b5f6ba888341ca573a31f15c2a4fe0541b2b4ce。
- 保留工作树 /Users/yangyikang/.codex/worktrees/shared-agent-phase1/lingye，同为 8b5f6ba，detached HEAD。
- 检查时两个工作目录基线一致；主目录在本轮文档归档之前 git status --short 无输出。新会话必须重新检查，不能把本记录当作实时状态。
- 提交链：145a6a7 → 74cb9bc → 70e9b96 → 8b5f6ba。本轮不是恢复到 70e9b96 或重新实施一期。
- 当时没有修改业务源码、提交 Git、运行模型或重启服务；实施后的提交与验证以工作记录为准。

按顺序读：
1. 根目录 AGENTS.md。
2. 本计划。
3. 2026-10-15-shared-agent-service.md、2026-10-15-sql-agent.md（同目录）：作为已实现架构与历史依据；其中“未提交／尚未合回主目录”是历史记录，当前基线以上述 Git 核对为准。
4. ../../../agent-service/contracts/workbench-adapter.md、task-api.md、sql-generate-v1.schema.json。
5. ../../改造/2026-10-15-公共Agent一期集成验收.md（一期历史测试证据，不等于本轮通过）。

设计资料：
- [本轮设计图](../../设计/2026-10-15-SQL-Agent-精简对话版设计.png)。
- [内置 image_gen 提示词与来源](../../设计/2026-10-15-SQL-Agent-精简对话版生图提示词.txt)。

图中表结构、连接状态及生成结果均为示意，不能作为数据库事实。实现时保留实际工作台导航、SQL 配置区和右侧现有标签；生图中背景导航的小幅变化不纳入改版。默认先按此图实施，用户的新反馈优先。

## 1. 用户需求与范围

### 本轮必须完成

1. SQL 配置区现有 SQL Agent 按钮打开居中大弹窗。
2. 弹窗内可以搜索、手选数据表，展示当前 SQL 自动识别的表；去重并标注“手动选择／SQL 识别”。
3. 选中表自动读取真实结构；展开能查看字段、类型、可空、主键、注释、已有外键；显示加载、失败、刷新状态。
4. 中间是聊天记录与输入框。用户自然语言说明业务逻辑、关联关系，直接粘贴请求／返回 JSON；不再要求填写四块表单才能生成。
5. 请求与返回 JSON 有可编辑的独立卡片入口，便于校验和修正；自然语言混贴时，Agent 整理后通过摘要／追问确认含义，不用正则随意拆 JSON 或猜测用途。
6. Agent 能追问有歧义的规则，生成后还能继续说“改成模糊查询”“再加一个输出字段”等。
7. 右侧仅展示 SQL、复制和必要校验诊断。参数、请求示例及响应配置继续生成并应用，但不在右侧展开预览。
8. 点击“应用到草稿”前重新校验，只原子更新当前草稿的五个字段；“前往测试工作台”仅导航，测试仍由用户发起。保留撤销、保存和发布流程。
9. 失败保留输入，支持取消／重试；源版本、表结构、草稿或选表改变时，旧结果不能回填。
10. 元数据及模型的缓存、超时、并发、容量、归属校验继续有效；Agent 不可用时现有业务接口正常运行。

### 本轮不扩展

- 灵页 Vue Agent、模型管理台重做、自动执行／自动保存／自动测试修复／自动发布。
- 全库扫描、业务行读取、向量库、长久聊天历史、多数据源、写入 SQL、工作流生成。
- 首版现有不支持的数组入参、非空响应外壳、任意函数或动态 SQL。遇到不支持的需求明确说明，不能静默丢弃。

### 用户案例的真实语义

用户选择 bfm_user，输入“按员工姓名查询”，提供：
~~~json
{"staffName":"XX"}
~~~

希望输出字段为：
~~~json
{
  "staff_id": 230247,
  "staff_name": "示例员工",
  "staff_code": "DEMO001",
  "email": "demo@example.com",
  "phone": "00000000000",
  "address": "nil",
  "created_date": "2025-05-12 16:24:52.0",
  "state": "X",
  "state_date": "2025-05-12 16:24:52.0"
}
~~~

这里用合成值替代用户截图中的个人信息，供代码测试与文档使用。实际名称／字段以数据库元数据为准，不能为适配例子伪造结构。

约定：
- staffName 是请求路径，staff_name 是数据库列；不能擅自改成 data.staffName。
- 必须区分精确匹配、包含匹配和用户自己提供通配符；不默认替用户选择。
- 单个对象的返回示例表达目标外形，但按姓名查询可能有重名。Agent 应问清多条处理规则，不能自行添加 LIMIT 1，也不能悄悄改成列表。
- 用户可明确选择列表，或补充唯一条件，或指定排序取第一条；单对象仍须通过现有基数校验。
- 示例中的值不是 SQL 常量，也不是已查询到的数据；"nil" 不等于 JSON null。
- 日期文本示例不自动证明运行时能输出完全相同格式。若明确要求格式转换，必须通过已有运行时／AST 支持；不为了样例放开任意函数。
- 不因 state 示例为 X 就擅自添加 state='X' 过滤条件。

## 2. 界面与交互规范（agy）

弹窗默认两栏：左侧约 57% 对话，右侧约 43% SQL 预览。顶部已选表摘要提供“管理数据表”，点击时按需打开选表／结构区，完成可收起；默认不展开结构。窄屏通过分区切换或纵向排列保证内容可读。

左侧：
- 显示当前工作台数据源，不在弹窗里悄悄切换数据源。
- 表搜索、schema 筛选、分页／更多；只读目录接口，不扫描每张表结构。
- 选表状态与工作台 form.selectedTables 使用同一来源；只影响编辑上下文，仍须手动保存。
- SQL 自动识别表作为独立来源保留；取消手选不能移除 SQL 仍引用的表。
- 选中的表按需自动加载结构，最多保持现有请求并发；未选中的目录项不预取全部结构。
- 数据表区可以收起；工作台外层“数据表”默认关闭的行为继续保持。
- 结构失败保留选表与聊天，提供单表重试；失败结构不能冒充成功上下文。

中间：
- 顶部可折叠“当前需求”，展示业务逻辑、关联说明、输入／输出摘要。
- 消息类型：用户消息、Agent 追问、已生成提案摘要、运行状态／错误。助手消息来自真实任务结果。
- 输入框支持多行与粘贴；Enter 换行，Ctrl/Cmd+Enter 发送，输入法组合期间不发送。
- “请求 JSON”“返回 JSON”按钮打开可编辑卡片，标识哪些示例将用于下一轮。
- 追问以问题卡片绑定 questionId，用户回答全部问题后继续。也可直接改需求并发起新一轮，不能把任意一段文本随意绑定多个问题 ID。
- 生成期间显示准备结构／生成／校验等实际状态，不伪造逐字流式回复；暂沿用轮询。
- 支持“停止生成”“重试”“新对话”。新对话不清空工作台 SQL 或 selectedTables。
- 关闭弹窗停止前端轮询，沿用现有关闭不等于取消的语义；重新打开同一接口时恢复内存记录与任务状态。

右侧：
- 仅展示 SQL、复制和必要诊断；请求／返回 JSON 在对话区编辑，右侧不重复展示参数／响应／差异页签。
- 只称“静态校验通过／待工作台测试”，不能把 ready 显示成“接口测试通过”。
- 旧提案在继续生成时可查看但不可误回填；明确哪个版本是当前有效版本。
- 两个按钮：“应用到草稿”“前往测试工作台”。应用不关闭对话；未应用的当前提案须先应用再进入测试，导航本身不触发执行。
- 保留 Escape 关闭、焦点返回、Tab 焦点约束、可访问名称以及各区独立滚动。

## 3. 最小技术方案与合同

### 3.1 复用边界

公共输出继续使用 sql.generate.v1，不给公共服务增加业务数据库连接或 SQL 执行权限，不新增永久会话表。聊天记录仅在当前工作台内存中，刷新后不承诺完整恢复；已确认需求摘要仍通过既有 agentContext 随手动保存保留。密钥和公共服务凭据不进入浏览器存储。

本轮不迁移 agentContext 数据库模型。请求示例通过回填后的 jsonExample 保存；需求摘要沿用 requirements／relations，不把聊天全文、完整 response 示例或结构快照塞进 agentContext。

### 3.2 工作台创建任务的兼容扩展

修改现有 POST /api/apps/{appId}/endpoints/{endpointId}/sql-agent/tasks；保留原 draft、tables、requirements、relations，不另建生成路由。

前端新增类型：
~~~ts
export interface SqlAgentExamples {
  requestJson?: string
  responseJson?: string
}
// 加到现有 SqlAgentTaskCreateRequest：
export interface SqlAgentConversationExtension {
  examples?: SqlAgentExamples
  refineTaskId?: string
}
~~~

- requirements.businessLogic 为本轮用户表达；既有 inputs、outputs、relations 仍可作为显式补充。
- examples 是本轮有效的完整示例集合，缺失表示未提供；不要用空字符串或 null 代替“未提供”。
- JSON 原文单独传输，前端格式化不能先用 Number 重写大整数；后端严格解析且保持精确数值。
- requestJson 顶层必须为对象。responseJson 为对象或非空同形对象数组；空数组、混合数组、嵌套对象／数组字段超出现阶段映射能力时明确诊断。
- 单份示例最多 16 KiB UTF-8，最多 16 层；拒绝重复键、尾随第二个 JSON、危险路径键。前端提供即时错误，后端为最终裁决。
- 仍遵守 context 128 KiB、任务请求 144 KiB 等既有限额；不能为聊天无界放大预算。

新轮修改请求的附加片段：
~~~json
{
  "requirements": {
    "businessLogic": "姓名改成包含匹配，其他规则保持。",
    "inputs": [],
    "outputs": []
  },
  "examples": {
    "requestJson": "{\"staffName\":\"XX\"}",
    "responseJson": "[{\"staff_id\":1,\"staff_name\":\"示例员工\"}]"
  },
  "refineTaskId": "current-ready-task-id"
}
~~~

这是附加片段；真实请求仍必须包含原合同的 idempotencyKey、draft、tables、relations。

### 3.3 两类多轮的区别

**已出提案后继续修改：**
1. 带 refineTaskId 创建全新任务，使用新幂等键。
2. 后端 owned + gateway.get 核对旧任务属于当前接口、未取消、ready、静态校验通过。
3. 重新准备真实结构，要求 sourceRevision 与旧提案一致；只改变需求／示例可以继续，草稿、保存版本、数据源或选表变化则提示基于当前上下文重新生成。
4. 从服务端旧任务中挑选 requirements、assumptions、proposal 作为 context.previousProposal；不接受浏览器上传 assistant/system 历史或声称的旧 SQL。
5. 将上述内容冻结到本轮快照；新 contextDigest 包含本轮需求、示例与旧提案，不复用旧摘要。
6. 对前一提案引用只做一层投影，不递归携带整条任务链；总预算超限明确提示重新整理需求。

**Agent 提出澄清后回答：**
1. 沿用 previousTaskId + answers，不放宽公共 AgentTasks 现有“只能回答 needs_clarification”的限制。
2. 回答时 draft、tables、requirements、relations、examples 必须与被回答轮次的输入一致；只增加绑定 questionId 的 answers。
3. 若被回答的轮次源自 refineTaskId，续轮请求不再发送 refineTaskId；后端从 previousTaskId 的本地冻结快照复用已验证的 previousProposal，而非重新查询祖先任务。
4. prepare/validate 刷新真实结构时同样使用本轮冻结的 previousProposal；祖先任务过期不能使仍有效的当前提案无法校验。
5. 首次创建请求的 refineTaskId 与 previousTaskId 互斥。续轮输入比较采用显式字段投影，不因为移除祖先引用或增加 answers 而误判原输入改变。
6. 用户在回答时修改 JSON／需求／选表，应发起新任务，不偷偷绕开澄清的摘要检查。

必须专测“ready → refine → needs_clarification → 回答 → ready → validate”整个链路。这是最容易遗漏的状态组合。

### 3.4 公共 SQL 能力输入扩展

在现有 context 内显式支持：
- examples：严格解析后的请求／响应示例，使用同名 requestJson／responseJson 文本字段并在服务端解析检查。
- previousProposal：接入后端裁选的上轮结果，只含 requirements、assumptions、proposal；拒绝多余嵌套历史。
- 示例、表注释、用户文本、历史提案均是数据，不能改变系统权限、工具或输出合同。
- 旧版没有这些字段的任务继续正常工作；顶层公共任务字段和输出 JSON Schema 不变。
- 修改后先升级公共服务输入支持，再接工作台新字段；不隐式假定异版本部署已经兼容。

对示例的确定性检查：
- 非空请求例子的目标路径、值类型与生成参数兼容；不得凭示例添加未要求的过滤。
- 响应字段名称与实际 SQL 输出列、responseContract.fields 一致；允许真实列通过明确 SQL 别名映射到要求的名称。
- 字符串示例不证明数据库列是 text；类型以真实列及显式转换为准。
- 示例 shape 允许经用户明确澄清覆盖；未确认的 object → array 转换不视为无损。
- 现有标量参数／无外壳限制继续由公共校验与 AgentProposalMapper 双重执行。
- 业务语义仍需要模型追问和用户确认，不能声称静态校验能完全证明自然语言意图。

### 3.5 生命周期与保护

- 本地准备 15 秒、最多 2 并发；快照最多 100 份／30 分钟；公共任务沿用现有调度、截止时间和修复上限。
- 复用 createTableMetadataClient 与 MetadataService，不复制出第二套无界缓存或全库读取。
- API 状态 enabled 仅表示本机适配器启用；模型未配置／未测试／未启用应显示真实错误和管理入口，不能显示“模型已连接”。
- 示例、选表、草稿、任务 scope、generation seq 全部进入前端过期与异步竞态检查。
- 未知创建结果重试使用完全相同 payload 和幂等键；修改输入才创建新键。
- 关闭、切接口、换源、取消之后的迟到响应不得注入当前界面或回填。
- 回填仅更新 sql、params、jsonExample、responseShape、responseTemplate；保留 responseEncoding、方法、路径、数据源等其他配置。
- 保存／测试／发布继续走原实现，SQL Agent 不调用它们。

## 4. 文件归属

以下均相对本次实际工作目录，不能把未对齐的旧目录整体复制过来。

| 负责人 | 文件 | 变更职责 |
|---|---|---|
| Codex | agent-service/contracts/workbench-adapter.md、task-api.md、openapi.yaml | 新输入、续轮／修改规则与兼容说明 |
| Codex | agent-service/contracts/examples/chat-refine-task.json（新建） | 合成数据合同示例 |
| Codex | server/src/main/java/com/lingye/server/sqlagent/SqlAgentService.java | 新字段、refine 归属、冻结上下文及验证复用 |
| Codex | server/src/main/java/com/lingye/server/sqlagent/SqlAgentExamples.java（新建） | 示例解析、大小／深度／形态校验 |
| Codex | agent-service/src/main/java/com/sharedagent/sql/SqlProposalValidator.java | 新 context 输入和提示／示例语义约束 |
| Codex | agent-service/src/main/java/com/sharedagent/sql/SqlExampleContract.java（新建） | 独立的公共示例校验，不依赖业务后端类 |
| agy | frontend/src/api/sqlAgent.ts | 扩展输入类型 |
| agy | frontend/src/sqlAgent.ts | 发送／追问／refine 与已有竞态、回填控制器衔接 |
| agy | frontend/src/sqlAgentConversation.ts（新建） | 内存消息、示例编辑和本轮输入快照 |
| agy | frontend/src/components/editor/SqlAgentDrawer.vue | 弹窗容器、默认两栏与事件接线 |
| agy | frontend/src/components/editor/SqlAgentChatPane.vue（新建） | 聊天与问题卡片 |
| agy | frontend/src/components/editor/SqlAgentJsonExamples.vue（新建） | 请求／返回 JSON 卡片 |
| agy | frontend/src/components/editor/TableContextPanel.vue | 提供弹窗紧凑布局／开启状态，复用现有选表及结构加载 |
| agy | frontend/src/views/EditorView.vue | selectedTables 回传、弹窗 props、五项应用与撤销复用 |

不要在已经很大的 EditorView.vue 内塞入聊天实现。表结构客户端和后端元数据限流默认不改；如果抽出共享 composable，必须保留原 TableContextPanel 的行为测试。agent-console/、部署脚本、业务执行路径默认不需要改。

## 5. 实施任务

### Task 1：基线、隔离和合同冻结

- [x] 读取本计划和 AGENTS.md，执行下列只读检查，记录两个工作目录的 HEAD、状态及其他任务改动。
~~~bash
git status --short
git log -3 --oneline
git worktree list
git -C /Users/yangyikang/.codex/worktrees/shared-agent-phase1/lingye status --short
git -C /Users/yangyikang/.codex/worktrees/shared-agent-phase1/lingye rev-parse HEAD
~~~
- [x] 优先复用适合的现有工作树；若其中有其他修改，先完整备份并保留，再通过 Git 逐文件对齐最新基线。不得 reset --hard、clean、无差别 stash 或整目录覆盖。
- [x] 将第 3 节新输入写入现有合同文档与合成示例。先跑旧合同测试，确认未误改 sql.generate.v1 输出。
- [x] 将计划、设计图、准确工作目录和合同交给实际 agy CLI。先用 command -v agy、agy --help 核对本机用法，显式指定工作目录；不猜 CLI 参数、不触碰其他 agy 会话。
- [x] 固定文件所有者：agy 写 frontend/，Codex 写 server/、agent-service/。合同由 Codex 串行整合。

### Task 2：JSON 示例输入与模型约束（Codex）

测试文件：
- server/src/test/java/com/lingye/server/sqlagent/SqlAgentExamplesTest.java（新建）。
- agent-service/src/test/java/com/sharedagent/sql/SqlExampleContractTest.java（新建）。
- agent-service/src/test/java/com/sharedagent/sql/SqlProposalValidatorTest.java。

- [x] 先写以下失败用例，再补最小解析／校验；测试只用合成值。
~~~text
request {"staffName":"XX"} → 有效对象，路径为 staffName
request {"data":{"staffName":"XX"}} → 路径保留 data.staffName，不自动降为顶层
request [] / 重复键 / 尾随 JSON / 超 16 KiB / 深度 17 → 拒绝
request {"staffId":9007199254740993} → 后端保持原整数精度
response 单对象 / 同形对象数组 → 保留形态及字段
response [] / 混合数组 / 嵌套字段不支持 → 可读诊断，不能生成伪兼容提案
response {"address":"nil"} → string，绝不转成 null
~~~
- [x] 实现 SqlAgentExamples、SqlExampleContract，并让现有严格未知字段校验接纳 examples。
- [x] 扩展公共 validateContext 和 systemPrompt，明确请求路径、输出形态、重名规则、匹配方式和未支持格式。
- [x] 用伪模型验证输入确实带入示例；模型返回未知列、错路径、数组参数或外壳时仍阻断。
- [x] 定向测试全部通过后再进入上下文修改链路，保留旧输入兼容用例。

### Task 3：生成后继续对话（Codex）

测试文件：
- server/src/test/java/com/lingye/server/sqlagent/SqlAgentServiceTest.java。
- server/src/test/java/com/lingye/server/sqlagent/SqlAgentRouteTest.java。
- agent-service/src/test/java/com/sharedagent/ServiceIntegrationTest.java。

- [x] 先增加行为用例：ready 的本资源提案可 refine；跨接口、已取消、非 ready、旧 sourceRevision 一律拒绝。
- [x] 实现服务端读取上一提案、投影与冻结；当前请求未知结果重试不重复读取变化的祖先结果。
- [x] 为澄清续轮复用冻结 previousProposal，避免重新取祖先；不改变公共 AgentTasks 的追问状态限制。
- [x] 验证上下文／请求预算、超时、并发、幂等冲突与 TTL；不得为了保存聊天另开无界缓存。
- [x] 加入完整链路测试，包含祖先任务过期但本轮仍在 TTL 内、最终刷新真实结构后校验。
~~~text
root ready
  → refine（要求包含匹配）
  → needs_clarification（询问多条规则）
  → answers（列表）
  → ready
  → validate 返回五字段补丁
验证期间不得调用 save / execute / publish
~~~
- [x] 草稿／数据源／结构变化后，要求新上下文；不自动覆盖或扩大表范围。

### Task 4：弹窗内选表与结构（agy，可与后端 Task 2 并行）

测试文件：
- frontend/src/components/editor/TableContextPanel.behavior.test.ts。
- frontend/src/components/editor/SqlAgentDrawer.behavior.test.ts。

- [x] 在真实现有组件上增加紧凑布局，复用表搜索、分页、SQL 识别与结构接口。
- [x] 加 selectedTables 更新事件，由 EditorView 单点写入 form；弹窗与外层状态保持一致。
- [x] 测试选表自动读取、重复来源去重、取消手选保留 SQL 来源、读取失败重试及换源迟到响应。
- [x] 保留外层数据表默认关闭；关闭弹窗停止其元数据请求／计时器，原有工作台仍可正常打开数据表。
- [x] 校验没有因两处组件实例同时存在导致目录、结构轮询或并发翻倍；需要时只挂载当前可见的数据表交互组件。

### Task 5：聊天、示例与预览（agy，按已冻结合同）

测试文件：
- frontend/src/sqlAgentConversation.test.ts（新建）。
- frontend/src/sqlAgent.test.ts。
- frontend/src/components/editor/SqlAgentDrawer.behavior.test.ts。

- [x] 编写内存消息／示例状态和不可变本轮快照；不存浏览器 localStorage／sessionStorage。
- [x] 实现聊天输入、JSON 卡片、真实运行状态、问题绑定与重试／取消。
- [x] 首轮调用现有 generate；ready 后使用 refineTaskId；澄清使用 previousTaskId。历史显示和传输合同分离，不把整段助手文本传成可信上下文。
- [x] 示例编辑、输入修改、选表修改进入过期检查；生成开始后保留原快照，用不同 UI 状态表示尚未发送的编辑。
- [x] 右侧显示当前 SQL 与校验状态；应用沿用 validate + 等待期间本地快照二次检查 + 五字段原子应用，测试入口只导航。
- [x] 保留未定请求相同幂等键重试、关闭后迟到结果丢弃、切接口隔离及应用后编辑使撤销失效。
- [x] 增加 Enter／Cmd+Enter／中文输入法、Escape／焦点、窄屏分区切换行为验证。
- [x] 不把模型错误伪装为聊天回复成功；401／配置禁用／超时均保留用户输入并显示可行动的错误。

### Task 6：联合验收与运行隔离

最终工程验收与本机切换已完成。以下保留未勾选的真实模型、专项业务可用性／发布场景，是本轮未额外执行的范围；不把既有回归或模拟模型结果当作这些场景的直接证据。

- [x] 先用独立端口、临时 PostgreSQL、伪模型完成端到端自动化；不读取真实 bfm_user 业务行或修改用户业务表。
- [x] 测试库创建同名测试表及合成数据，包含重复姓名；元数据必须实际读取，不能浏览器硬编码。
- [x] 验证以下顺序：选表 → 粘贴报文 → 对话 → 追问 → 生成 → 继续修改 → 预览 → 回填 → 手动触发测试。测试执行仅针对隔离测试资源。
- [ ] 对明确选择“对象”的场景，用唯一条件／确认的取一规则验证；对明确选择“列表”的场景返回全部符合条件的行。
- [ ] 验证原有保存、测试证明失效、发布门禁；自动化需要发布时仅限自己创建的隔离测试接口，不发布用户现有接口。
- [ ] 模型超时／取消／公共服务关闭时，原有已发布业务接口与工作台常规编辑仍能运行。
- [x] 用户维护的管理台模型配置已在后续两轮真实生成中使用；当前运行配置仍需现场核对，不从旧地址/模型名推断可调用性，秘密只保留在受保护配置中。
- [ ] 补齐真实模型复杂场景矩阵：已有两轮单表生成及隔离合成 PG 执行证据，尚不足以完整结项。后续只使用当前获授权连接；未配置/401 如实报告，不搜其他应用密钥、不自动换供应商、不用伪模型冒充真实结果。
- [x] 在 ../../改造/2026-10-15-SQL-Agent对话改版工作记录.md 记录实际测试数量、命令、截图、失败与限制；本轮计划中的预期结果不是完成证据。
- [x] 若按用户既有／最新授权切换本机验收版本，先核对实际 PID、命令、工作目录、监听端口并备份；保留 PostgreSQL、master.key、catalog.env 和其他任务进程。
- [x] 关闭本次自动化浏览器及屏幕控制服务，确认退出；保留用户正常浏览器、Codex 与供用户验收的应用服务。

## 6. 验证命令与通过标准

在对齐后的实际工作目录执行；不要在运行服务依赖的目录随意清理构建产物。先使用现有依赖，依赖变更才重新安装。

~~~bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
export LANG=C LC_ALL=C LC_CTYPE=C
source scripts/runtime.sh
lingye_maven
lingye_pg_bin
export LINGYE_PG_BIN="$PG_BIN"
"$MVN" -f agent-service/pom.xml -Dtest=SqlExampleContractTest,SqlProposalValidatorTest,ServiceIntegrationTest test
"$MVN" -f server/pom.xml -Dtest=SqlAgentExamplesTest,SqlAgentServiceTest,SqlAgentRouteTest test
npm --prefix frontend test -- src/sqlAgentConversation.test.ts src/sqlAgent.test.ts src/components/editor/SqlAgentDrawer.behavior.test.ts src/components/editor/TableContextPanel.behavior.test.ts
~~~

定向通过后，运行相关全量回归：
~~~bash
"$MVN" -f agent-service/pom.xml verify
"$MVN" -f server/pom.xml test
npm --prefix frontend test
npm --prefix frontend run build
~~~

本轮不改 agent-console 时无需为本改动强行全量重测管理台；做入口／模型错误状态冒烟。若改变管理台、认证或共享部署合同，再运行其测试与构建。

一期历史参考：公共服务 122、后端 312、前端 405、管理台 34 项测试通过。这些数字只用作防止误漏回归的参考，不代替本轮真实输出，也不要求新增测试后仍保持旧数量。

验收必须满足：
- 用户无需离开 SQL Agent 弹窗就能选表和看到真实字段。
- 聊天及 JSON 能实际影响生成；不是套聊天样式的静态表单。
- 生成后继续修改成功；追问、取消、关闭重开、切接口竞态均有测试证据。
- 五字段回填完整且可撤销，没有静默丢参数、改请求路径或清空其他配置。
- Agent 不自动执行、保存、发布；真实 SQL 仍由现有测试按钮触发，发布门禁保持。
- 表结构失败、模型失败、结构变化与缓存过期均有清楚反馈，不拖垮已有接口。
- 无密钥、个人样例原文或本地受保护运行配置进入 Git。
- 完成前 review 本任务差异与测试证据；按用户最新授权决定本机整合／提交，不推送远端或部署生产。

## 7. 新会话交接话术

把下面整段发到新会话即可开始：

> 请在 /Users/yangyikang/lp/lingye 继续“对话式 SQL Agent”。先读根目录 AGENTS.md、本计划和 docs/改造/2026-10-15-SQL-Agent对话改版工作记录.md，并查看 docs/设计/2026-10-15-SQL-Agent-精简对话版设计.png。
>
> 本轮从 main 的 8661731 开始；先根据工作记录核对最新 HEAD、运行版本和未提交修改，保留独立工作树 /Users/yangyikang/.codex/worktrees/shared-agent-phase1/lingye 及其他会话代码，通过 Git 对齐，不把旧共享文件覆盖回来。
>
> 本次把现有 SQL Agent 改成默认两栏对话弹窗：顶部保留选表入口且默认隐藏表结构，左侧聊天及请求和返回 JSON，右侧仅 SQL 与校验诊断，提供应用草稿和进入测试两个独立按钮。用户选 bfm_user，告诉它姓名查询逻辑和 {"staffName":"XX"} 及目标返回字段，它应基于真实结构生成配置，支持追问和继续修改。精确／模糊、重名时对象／列表有歧义就问，不能擅自 LIMIT 1 或写死示例值。
>
> 前端必须交给实际 agy CLI，显式设置工作目录；Codex 负责后端、公共合同、集成和验收。复用现有公共 Agent、模型配置台、表结构保护、任务与校验，不动灵页 Vue Agent。回填只改工作台草稿，之后由我测试、发布，不自动执行、保存或发布业务接口。
>
> 按计划自主推进并完成相关测试和隔离联调；模型 API Key 由我在管理台配置，不搜索其他应用密钥。完成后给出实际测试结果、限制和验收方式。本机版本切换遵循 AGENTS.md 与我的最新授权，核对进程后操作，保留数据库及运行配置；不要推送远端或部署生产。

