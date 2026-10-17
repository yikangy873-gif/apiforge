# SQL 查询计划与确定性编译实施计划

> **For agentic workers:** 使用 executing-plans 逐项实施；后端响应编译器与只读审查并行，frontend 仅由实际 agy CLI 修改。

**Goal:** 员工手机号查询由模型理解需求、程序生成 SQL/参数/返回配置，真实模型重复验证并以隔离合成数据验证业务结果。

**Architecture:** 工作台冻结 context 增加 `generationMode=query-plan.v1`，模型只返回有界的表、列、请求字段映射或澄清问题。公共 Agent 编译为现有 sql.generate.v1 proposal，保留现有静态校验、手动应用、测试/保存/发布边界；新模式绝不回退到模型自由 SQL/Groovy。

**Tech Stack:** Java 21、Jackson、现有 SQL AST/Groovy 校验、JUnit、Vue/Vitest（agy）。

## 1. 冻结最小合同

模型计划形状：
```json
{"status":"planned","questions":[],"table":"ids_busi.bfm_staff","fields":[{"column":"staff_name","outputField":"staffName"},{"column":"staff_code","outputField":"staffCode"},{"column":"staff_id","outputField":"staffId"}],"filters":[{"column":"phone","requestPath":"phone"}]}
```
单表、必填非空标量等值参数、全量匹配行、输出唯一平面行数组。当前不支持 JOIN/聚合/排序/分页/可选条件/单对象取首行；需求出现这些语义须追问/明确不支持，不能忽略。字段/表/请求路径来自真实快照与最新示例的枚举；不接受 SQL、脚本、表达式或示例值。

响应结构从最新 responseJson 解析：允许根数组或对象内唯一行数组；行内字段必须全部映射，行外只允许已知协议标量字段常量。程序安全编码并生成受限 Groovy，仍使用现有运行器。空行生成空数组，不写死员工样例、不去重、不 LIMIT 1。

## 2. 后端编译与测试

Files: `agent-service/.../sql/SqlQueryPlan.java`、`SqlPlanResponse.java` 及对应测试；`capability/AgentRegistry.java`、`task/AgentTasks.java`。

- [x] 先加失败测试：员工完整合同、映射错列、未知表/列、类型保真、输入值不进入 SQL、缺失/重复绑定、嵌套响应空行/多行、null/引号/大整数、不支持结构和 SQL 注入文本。
- [x] 实现 context 专属 Schema、提示词、计划语义检查、确定性 SQL 与参数生成。示例：`SELECT "staff_name" AS "staffName" ... WHERE "phone" = :phone`。
- [x] 计划错误进入现有有界修复（最多三次总调用），不增加无限重试；无效计划不能成为 ready。
- [x] 运行公共服务测试；兼容老公共调用方，工作台新请求始终使用计划模式。

## 3. 接入与前端

Files: `server/.../sqlagent/SqlAgentService.java` / test；前端由实际 agy 独占。

- [x] 接入测试先证明 context 含服务端固定 generationMode，浏览器不能选择自由代码生成。
- [x] agy 保留一个生成入口，调整真实阶段说明、生成后的配置摘要和不支持/澄清展示；不伪造成功或自动应用。
- [x] 跑前端专项与构建；浏览器以新加载页面验证，避免热更新混合旧组件。

## 4. 实际验证与交付

- [x] 编译器生成结果用隔离合成员工数据执行 SQL 和 Groovy：零/一/多结果、中文、null、引号、大整数，输出与预期完整 JSON 比较。不在用户业务库执行。
- [x] 核对 PID/cwd/端口/LaunchAgent 与产物，更新本机服务。
- [x] 配置的真实模型按员工完整示例至少 10 次独立生成并 validate，记录每次状态/耗时/语义断言；不将静态 ready 表述为业务执行证明。实际调用次数未另行采集，三次预算由集成测试验证，见验收记录。
- [x] 更新现状、计划索引、合同与验收记录，记录支持范围和剩余限制；清理本次屏幕/自动化进程。

完成证据：[验收记录](../../改造/2026-10-16-SQL查询计划验收.md)。最后收尾时间 2026-10-16 17:38，前端 105 项和构建由主任务在 agy 退出后复跑。

验证命令：`source scripts/runtime.sh; lingye_maven`，公共服务 `"$MVN" -q -f agent-service/pom.xml test`，接入 `"$MVN" -q -f server/pom.xml -Dtest=SqlAgentServiceTest,SqlAgentRouteTest,GroovyProposalMappingTest,GroovyResponseTransformTest test`；前端 `npm --prefix frontend test -- src/sqlAgent.test.ts src/sqlAgentConversation.test.ts src/components/editor/SqlAgentChatPane.test.ts src/components/editor/SqlAgentDrawer.behavior.test.ts`、`npm --prefix frontend run build`。
