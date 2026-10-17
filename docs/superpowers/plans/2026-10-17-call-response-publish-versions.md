# 调用日志响应与发布版本修复计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans. Steps use checkbox syntax for tracking.

**Goal:** 新调用日志保存脱敏后的实际响应；仅成功发布分配可读版本号，未发布保存保持草稿。

**Architecture:** 保留 revisionId、rowVersion、测试指纹与发布门禁。revisionNumber 仅属于发布快照；加载只为保留快照补号，不为草稿补号。历史发布编号保持原样，不追溯重编号。主任务唯一修改 Platform，实际 agy CLI 负责前端。

**Tech Stack:** Java 21、Main/ContractServer、file/PostgreSQL catalog、Vue 3、Vitest、Maven/JUnit。

---

### Task 1: 响应采集

**Files:** `server/src/main/java/com/lingye/server/contract/Platform.java`、`ContractServer.java`（同目录）、`server/src/test/java/com/lingye/server/contract/CallLogResponseTest.java`。

- [x] 新测试断言正式 HTTP 响应与日志一致、嵌套脱敏、原响应不变、null 与历史缺字段区分、落盘重启保留。
- [x] 定向运行 `mvn -Dtest=CallLogResponseTest test`，记录现有 null/JSON 节点脱敏失败。
- [x] 在已有响应采集改动上统一保存 `row.put("responseBody", maskValue(mapper.convertValue(responseBody, Object.class)))`，包括 null。错误日志直接保存实际 failureShell，HTTP 保留 null。
- [x] 复跑定向测试和原调用日志测试。

### Task 2: 仅发布分配版本

**Files:** `Platform.java`、`server/src/test/java/com/lingye/server/contract/RevisionNumberTest.java`。

- [x] 将旧修订计数测试改为首次发布1、后续发布2；加入反复保存、恢复、下线再发布、旧草稿计数迁移、发布失败恢复及 PG 双实例冲突覆盖，先确认红测。
- [x] 创建设置 `revisionNumber=null; revisionSeq=0`；变更草稿/恢复/数据源分离设置 `revisionNumber=null`，保留新 revisionId 与测试失效行为。
- [x] 发布成功分支中、归档前执行 `if (endpoint.revisionNumber == null) endpoint.revisionNumber = allocateNext(endpoint)`，同步当前测试的编号。重复发布同修订复用编号。
- [x] `assignRevisionNumbers` 只基于历史/线上快照建立 byId；当前与测试编号只从相同已发布ID映射，seq取发布快照最大编号，忽略旧草稿计数。
- [x] `PublishedMemory` 保存并恢复 revisionNumber、testedRevisionNumber、revisionSeq；编号上限保持 JS 安全整数。
- [x] 定向运行 `mvn -Dtest=RevisionNumberTest,PublishRevisionGuardTest,PublishOnlySnapshotTest,RevisionTrialTest test`；不扩大流程模式改造/测试。

### Task 3: 前端与本机交付

**Files:** 实际 agy 修改 `frontend/src/` 中响应显示与草稿版本标签及相关测试；主任务维护本记录、项目现状、计划索引与验收文档。

- [x] agy 先补回归，再修正缺字段提示、真实 null 和草稿/草稿测试标签；发布合同与历史仍显示真实 vN，内部 UUID 门禁不变。
- [x] 主任务独立运行相关 Vitest 和生产构建，审查边界与代码质量。提交前追加结构化数组预览边界回归后，前端622项、后端66项专项及两端构建通过。
- [x] 编译到独立 release，核对托管 PID/目录/端口/配置后，仅更新本项目业务后端。保护数据库、主密钥和现有配置。
- [x] 读管理 API 核对运行版本和旧日志兼容；新增调用与页面发布验证仅用隔离合成数据，不执行用户业务 SQL，不保存发布现有接口。
- [x] 更新文档并检查差异，保留整合原有改动；本次按用户明确授权提交`main`并同步远程`origin/main`。页面验收后关闭本次IAB标签、临时服务与使用过的屏幕控制进程，核对无残留；保留正常应用服务。
