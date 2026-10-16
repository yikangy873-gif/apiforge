# SQL Agent 讨论、生成与应用分阶段实施计划

> **For agentic workers:** 按 executing-plans 在当前会话逐项实施；前端必须由实际 agy CLI 在 frontend 工作目录完成，不用普通子代理代替。

**Goal:** 默认发送只讨论需求，用户明确点击生成才产出可校验提案，用户明确应用才回填当前脚本草稿。

**Architecture:** 保留 sql.generate.v1 的旧调用默认生成语义，新增可选 interactionMode=discuss|generate 和同接口 conversationTaskId。讨论使用独立的小型输出 Schema，返回 discussed/message，不伪装为 ready；后端从已授权任务构造有界历史，生成阶段继续使用既有严格提案合同和校验。前端显示讨论与生成入口、参数预览及提案失效提示。

**Tech Stack:** Java 21、Spring Boot 公共 Agent、业务适配器、Vue 3/TypeScript、JUnit/Vitest。

---

## 边界

- 只改 SQL Agent 与脚本草稿链路；流程模式不改、不测。
- 保留当前所有未提交内容；不推送、不自动保存/执行/发布业务 SQL。
- 历史来自后端持有的同接口任务快照；浏览器不能提交任意 assistant 历史。最多 40 条、32 KiB，超过限制明确拒绝，不悄悄截断。
- 新讨论/输入变更后旧提案不可直接应用；重新生成完成后才可应用。
- 保留取消、幂等重试、冻结澄清、过期、归属校验与最新请求类型规则。

## Task 1：公共 Agent 讨论合同

**Files:** AgentCapability.java、AgentRegistry.java、AgentTasks.java；新增 sql/SqlDiscussion.java 和对应单测；ServiceIntegrationTest.java。

- [x] 添加失败用例：discuss 输出仅 status/message 可通过；讨论混入 proposal 或生成阶段返回 discussed 必须失败；历史角色、字节、条数检查。
- [x] `mvn -q -Dtest=SqlDiscussionTest test`，确认新行为缺失导致失败。
- [x] capability 增加 `outputSchema(context)` 默认兼容方法，SQL 按 context.interactionMode 选择讨论 Schema/提示词和验证器。讨论结果固定为 `{"status":"discussed","message":"需求说明或追问"}`，禁止生成可应用配置。
- [x] 调度器根据本轮 Schema 调用模型；discussed 为终态且 staticChecksPassed=false/runtimeVerified=false。
- [x] 集成验证讨论不执行 SQL、不生成提案，旧生成/澄清/修复仍正常。

## Task 2：业务适配器历史与应用门禁

**Files:** server/.../sqlagent/SqlAgentService.java、SqlAgentServiceTest.java。

- [x] 失败用例：讨论→补充→显式生成携带服务端历史；跨接口/变更数据源与表拒绝续聊；讨论不能 validate；同幂等键模式变化冲突。
- [x] 运行 `mvn -q -Dtest=SqlAgentServiceTest test`，记录失败。
- [x] 可选 interactionMode 默认 generate；conversationTaskId 与 previousTaskId/refineTaskId 互斥。持有同接口且同 sourceRevision 的任务才可引用。
- [x] prepare 构造 conversationHistory，按父任务冻结请求和受控结果追加用户/助手消息，保留 previousProposal；刷新校验只复用冻结历史。
- [x] 保持当前 ready/staticChecksPassed 应用门禁。

## Task 3：工作台交互（实际 agy CLI）

**Files:** frontend/src/api/sqlAgent.ts、sqlAgent.ts、sqlAgentConversation.ts、components/editor/SqlAgentDrawer.vue、SqlAgentChatPane.vue 及其专项测试。

- [x] 默认发送 interactionMode=discuss；独立「确认并生成」发送 generate。生成按钮可以使用已有讨论，首次直接生成要求有需求。
- [x] discussed.message 作为普通助手消息保留。引用最后成功的同作用域任务 conversationTaskId；澄清续轮保留原 interactionMode/历史，重试使用原载荷。
- [x] 用户发送讨论、修改输入/示例或澄清未完成时旧提案不可应用；右侧保留只读预览并提示需要重新生成。
- [x] 归属使用任务发起时的 source snapshot，不能在模型返回时捕获已变化的草稿。未知创建结果重复同一动作也复用冻结 payload/幂等键；显式 textArg 能在初始空需求时正常发送。统筹边界审查记录位于 /tmp/lingye-sql-discussion-agy-review.txt。
- [x] 右侧显示 SQL/返回脚本/参数的可读预览，应用仍须 validate 后回填，可撤销。
- [x] 用户追加：打开 Agent 时回显当前草稿 SQL、参数、请求示例、Groovy（后续已移除旧外壳预览），明确标为「当前草稿」而非已生成/已校验提案；保留同作用域已有对话和用户 JSON 编辑，不覆盖。模型使用 currentSql/currentParameters/currentResponse 作为修改参考，最新需求优先。
- [x] 先加有意义的行为用例并见失败，再实现；只运行 Agent 专项测试和生产构建，不运行流程测试。

## Task 4：验证、运行与文档

- [x] 公共 Agent 讨论/生成/澄清专项 + 业务适配器专项 + 前端 Agent 专项/构建通过。
- [x] 本机运行前核对 PID、启动命令、cwd、端口与 launchd；备份原产物，更新单实例 Agent 与后端 release。
- [x] 真实模型使用临时草稿只讨论与静态生成/validate；不应用、不执行、不保存、不发布 SQL。
- [x] 更新 workbench-adapter/task-api、项目现状、计划索引和当日工作记录，写清实际验证范围。
- [x] 如使用屏幕控制，结束时关闭本次控制服务和自动化浏览器。
