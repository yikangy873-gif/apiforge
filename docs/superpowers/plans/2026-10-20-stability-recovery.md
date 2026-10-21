# 稳定性首批加固实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. 独立模块按 dispatching-parallel-agents 分工；Platform、HTTP 共用入口和首页文档由根任务单独整合。

**Goal:** 修复缓存故障恢复后可能使用旧路由的问题，为业务写请求提供可持久化的幂等保护，并限制缓存、文件及日志的长期增长。

**Architecture:** 目录变更与缓存同步任务同事务保存，Redis 发布围栏先于目录提交建立，后台恢复只同步配置。业务幂等在副作用之前持久认领，成功返回可重放，处理中或结果不确定禁止重新执行。文件和日志采用有界容量及显式保留策略；既有文件和日志默认不自动删除。

**Tech Stack:** Java 21、PostgreSQL/Flyway、Redis/Lettuce、JUnit 5；兼容 Main 与 Boot 两个 HTTP 入口。

## 范围与兼容决策

- 起点 `c15b4a8`，工作树 `/Users/yangyikang/.codex/worktrees/stability-hardening-5784/lingye`。
- 本轮不改前端，不开展统一登录、多租户、Vue Agent 或业务 SQL 自动生成/执行。
- `Idempotency-Key` 对 POST/PUT/DELETE 显式启用；无请求头保留现有行为，并提供服务配置强制要求该头。GET 不产生幂等执行记录。
- 同一作用域和 key 的不同请求内容返回 409；并发请求不重复执行；服务崩溃后不自动接管未知执行。无法承诺外部系统或独立业务数据库的 exactly-once。
- 缓存故障导致无法建立安全围栏时，配置变更提交前失败；重启和重连后自动同步元库权威配置，不执行任何业务 SQL。运行请求继续不回源元库。
- 文件额度超限先拒绝写入；删除必须由显式 DELETE 发起。自动清理仅处理足够旧且确认未引用的临时/孤儿文件。日志归档删除策略默认关闭，启用后也保护在用定位器、未确认记录及 legacy 文件。
- 缓存旧 namespace 回收保留读者宽限期；失败重建也必须纳入回收，不能删除当前 active namespace。

## Task 1：持久缓存同步、故障围栏与 namespace 回收

**Files:** `server/.../cache/`、`store/CatalogRepository.java`、`store/PostgresCatalogRepository.java`、新增 `V7__route_cache_recovery.sql`（整合 main 后由 V6 改号）、缓存/隔离 PG 测试。Platform 接线由根任务完成。

- [x] RED：复现下线提交后 Redis 写失败再恢复仍能 resolve 旧版本；断点设置在目录提交与缓存 apply 之间。
- [x] RED：连续全量刷新及失败重建后的旧 namespace 可回收，active 和宽限期内 namespace 保留。
- [x] 实现数据库事务中的同步记录与提交前 Redis 围栏；持久状态驱动定时恢复及启动恢复，处理多实例竞争及提交结果未知。
- [x] 健康状态增加 pending/recovery 信息，未完成同步不能显示健康；所有有限等待、后台线程和关闭行为有测试。
- [x] GREEN：缓存专项与真实临时 PostgreSQL 验证；确认已发布请求不读元库。

核心验收：

```java
assertThrows(RuleException.class, () -> cache.resolve("/removed"));
assertEquals(false, cache.status().get("healthy"));
// 恢复完成后，删除的接口仍不可执行，发布的接口仅使用新快照。
```

## Task 2：业务请求幂等与副作用状态

**Files:** 新增 `server/.../idempotency/`、`V8__invocation_idempotency.sql`（整合 main 后由 V7 改号）；根任务修改 `Platform.java`、两个 HTTP 入口和状态查询管理入口。

- [x] RED：相同 key 并发调用只执行一次，重启后已完成请求重放同一业务响应；不同内容 409。
- [x] RED：认领记录持久化失败时不执行；业务已执行但结果保存失败时不能重新执行；过期响应不等于允许复用旧 key。
- [x] 实现 PostgreSQL 共享认领及 file 模式持久实现；只存请求指纹，响应加密；记录/响应有容量上限。
- [x] 幂等作用域包含方法、规范化路径及调用凭证摘要；请求指纹包含 body/query 和影响执行的 headers，忽略传输与跟踪头。
- [x] 根任务在正式调用入口接入，提供只读执行状态查询；重复请求不改变成功响应格式。重复请求头拒绝，不任意取第一个值。
- [x] 根任务将已提交事务、外部调用不确定性写入错误 details 和调用日志，保留现有成功响应及测试回滚行为。
- [x] GREEN：核心持久化/并发专项、Main/Boot HTTP 合同及隔离 PG 验证。

核心验收：

```java
assertEquals(1, executions.get());
assertEquals(first.body(), replay.body());
assertEquals(409, differentPayload.status());
assertEquals("unknown", restartedUnfinished.state());
```

## Task 3：文件与日志容量管理

**Files:** `server/.../files/`、`store/DurableCallLogStore.java`、新增策略类、对应测试；`application.yml` 的共用配置由根任务整合。

- [x] RED：多个文件累计超限、并发上传和磁盘水位不足时拒绝，已有文件可下载；删除后释放额度。
- [x] 实现文件总字节/数量限额、最小空闲空间检查、认证 DELETE 和只读存储状态；跨进程锁保护，异常清理及重启盘点。
- [x] RED：旧临时文件可清理，正在上传/有元数据引用的内容不得清理；符号链接不跟随。
- [x] RED：日志归档按显式配置的天数/字节数回收，保护当前 journal、legacy、读者定位器及未确认记录。
- [x] 实现日志磁盘水位与归档额度状态，压力下在业务 SQL 前拒绝新请求；默认保留历史归档。
- [x] GREEN：文件两入口 HTTP、容量并发与日志慢 force/归档/重启回归。

核心验收：

```java
assertThrows(RuleException.class, () -> upload(overQuota));
assertArrayEquals(original, download(existingId));
assertTrue(Files.exists(legacyJournal));
```

## Task 4：整合、独立审查与本机验收

**Files:** `Platform.java`、HTTP 共用入口、配置、对应合同、`docs/项目现状.md`、`docs/计划索引.md` 和本次验收记录。

- [x] 整合每个模块并核对合同；独立审查先检查需求，再检查并发、恢复、数据保护和资源释放。
- [x] 运行 `LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn verify`，工作目录为隔离工作树 `server/`。
- [x] 运行前端现有测试和构建，不修改前端；后端打包并记录实际测试报告数量。
- [x] 记录真实临时 PG/Redis 故障验收；不使用既有业务 SQL，不删除现有资源。
- [x] 更新现状、计划索引与合同，明确默认值、兼容范围、保留风险及本次实际结果。
- [x] 通过 Git 整合已验证提交至本机 main；按现有本机授权核对 PID/LaunchAgent/运行目录、备份后更新已验证 release，检查只读入口与实际加载产物；不推送远端。（2026-10-21 用户另行授权推送 origin/main）
- [ ] 清理本次临时服务与工作树，保留用户应用服务和数据。

## 验收回执（2026-10-20）

交接、审核发现、两轮修复与实际验证见[稳定性首批加固验收](../../改造/2026-10-20-稳定性首批加固验收.md)。迁移已按 main 改号为 `V7__route_cache_recovery.sql`、`V8__invocation_idempotency.sql`。后端全量 707 项、前端 701 项及构建通过；整合至本机 main 与更新运行服务待用户确认，未勾选两项保持待办。

2026-10-21：用户确认后快进 main 至 `26da839`，18080 与共用元库/Redis 的 18081 一起切换到新 release，元库 Flyway V6–V8 已执行，详见验收记录“整合与运行更新”。工作树与临时文件清理保留待办。
