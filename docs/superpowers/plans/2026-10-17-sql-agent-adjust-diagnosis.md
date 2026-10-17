# 已有 SQL 配置按最新需求调整：错误定位与修复

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development. 业务后端、公共 Agent 可并行修改不同文件；前端本次只读，保留主目录已有修改。

**Goal:** 数据源表结构读取失败时说明真实原因，并允许用户按“最新出入参要求”调整已有 SQL，避免将其误判成排序查询。

**Architecture:** SQL Agent 创建任务仍先读取真实结构，失败不绕过校验、不执行旧脚本或生成业务 SQL。接入层对已知元数据错误返回固定安全说明；查询计划仅排除明确的需求/入出参元话语，不放开真正取最新记录等不支持查询。

**Tech Stack:** Java 21、JUnit、现有 SQL Agent 适配器和 query-plan.v1 编译器。

### Task 1：元数据错误诊断（主代理）

Files: `server/src/main/java/com/lingye/server/sqlagent/SqlAgentService.java`、`server/src/test/java/com/lingye/server/sqlagent/SqlAgentServiceTest.java`。

- [x] 先增加元数据 `METADATA_TIMEOUT` / `METADATA_UNAVAILABLE` 的失败用例，断言状态、错误码和固定安全提示，底层私有文本不进入响应、远程创建次数为0。
- [x] 运行失败用例，确认旧实现折叠为 `SQL_AGENT_UNAVAILABLE`。
- [x] 实现已知错误的安全映射，保留400/404/429等原行为，未知失败仍脱敏。已有准备时限和并发限制不变。
- [x] 运行 `SqlAgentServiceTest` / `SqlAgentRouteTest` / `GroovyProposalMappingTest`。

### Task 2：最新需求误判（公共Agent子代理）

Files: `agent-service/src/main/java/com/sharedagent/sql/SqlQueryPlan.java`、`SqlJoinPlan.java` 及对应测试；可增加包内共享语义辅助函数。

- [x] 先增加单表与关联编译用例：“根据最新的出入参要求输出sql”应生成提案，最新嵌套请求绑定 `data.phone`，新响应替换旧脚本。
- [x] 增加保护：“根据最新要求取最新一条员工记录”和真正最新记录/排序查询仍澄清。
- [x] 观察失败后作最小修复，共用窄范围规则；不删除全部“最新”或放开排序/分页等能力。
- [x] 运行 `SqlQueryPlanTest` / `SqlJoinPlanTest` / `ServiceIntegrationTest`。

### Task 3：整合与现场验收（主代理）

- [x] 独立复跑相关测试、编译打包与差异检查，审查错误脱敏和真实排序保护。
- [x] 保留其他会话前端改动（该会话已自行提交为 `8734a4f`），通过 Git 整合本次后端/公共服务提交，不推送远端。
- [x] 核对并备份实际两个 Java PID、命令、工作目录、监听端口和托管配置；只更新已验证产物，不复制密钥或重建数据。
- [x] 用合成上下文验证“已有草稿+最新入参/返回要求”及缺表澄清。网络若恢复再验证真实结构生成；不自动应用、执行、保存或发布业务SQL。
- [x] 维护项目现状、计划索引、适配器合同及本次验收；清理本次工具进程，保留应用服务。


## 验收回执

独立专项129项、两工程打包、真实结构生成与应用前静态校验通过；最新记录与缺机构表两项保护仍澄清。运行服务及构建摘要已核对，部署过程异常与恢复经过见 [验收记录](../../改造/2026-10-17-SQL-Agent最新需求调整验收.md)。本次未执行、应用、保存或发布业务SQL；实现提交 `8bceaaa` 已快进整合本机main，未推送远端。
