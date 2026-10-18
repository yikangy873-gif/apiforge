# 接口工厂资源隔离与内存保护实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 修复慢数据源互相拖累、结果读取内存缺预算、慢客户端占用容量三个问题，每批独立测试和隔离 PostgreSQL 验收。

**Architecture:** 保留四通道及传输层总上限，按稳定数据源身份控制执行和有限等待，并预留正式调用容量。读取预算贯穿 JDBC、多语句、响应生成，提交前完成响应校验。响应发送使用独立期限和内存容量保护，超时只终止发送，不重放业务 SQL。

**Tech Stack:** Java 21、JDK HttpServer、Spring Boot/Tomcat 兼容入口、HikariCP、pgjdbc 42.7.13、JUnit、临时 PostgreSQL 16。

---

## 基线和边界

- 当前主目录已提交基线 `c4f6928`；主目录存在其他会话调用日志和前端未提交改动，本任务不覆盖。
- 实施目录 `/Users/yangyikang/.codex/worktrees/concurrency-resource-guards/lingye`，分支 `codex/concurrency-resource-guards`。
- 仅连接测试代码新建的临时集群与合成数据。不得启停 16332/18432 上的既有数据库，不调用真实模型。
- 保留 SQL 与写入组合、JSON 参数、受限 Groovy、默认响应及测试后发布门禁。不开展幂等、目录增量持久化、强版本或解析缓存改造。
- PostgreSQL 测试统一设置 `LANG=C LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin`，Java 21、Maven 3.9.9。
- 重要失败路径保持当前 transaction unknown 规则；不能用客户端超时推断业务回滚。

## Task 0: 基线证据

**Files:** `scripts/acceptance/ResourceConcurrencyBenchmark.java`、`docs/改造/2026-10-18-并发资源保护验收.md`。

- [ ] 运行后端全套基线，保存原始输出及 JUnit 汇总；环境失败只修正命令环境后复验。
- [ ] 制作可在基线和优化提交均运行的独立压测入口：临时 PostgreSQL、合成数据、相同 JVM/机器、同一请求模型，记录成功吞吐、成功延迟 p50/p95/p99、错误/拒绝、连接等待采样、堆峰值及 GC。
- [ ] 记录物理目标数据库与数据源/修订池的关系；连接总量按每实例各池之和乘应用实例数计算，不声称本地准入等于跨实例分布式限流。

验证命令（在本任务工作树）：

```sh
LANG=C LC_ALL=C JAVA_HOME=/Users/yangyikang/Library/Java/JavaVirtualMachines/jdk-21.0.12.1+1/Contents/Home LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -q -f server/pom.xml test
```

## Task 1: 数据源隔离

**Files:** `server/src/main/java/com/lingye/server/datasource/`、`contract/Platform.java`；按实际入口需要修改 `contract/ContractServer.java`、`bootstrap/web/RequestAdmissionFilter.java`；新增专用单测和 `contract/DataSourceIsolationPostgresTest.java`。

- [ ] 先写真实 PG 回归：同一慢数据源持续到达不应占满全部正式名额；另一数据源快查询仍成功。显式使用两个合成数据库/数据源，锁持有者由测试拥有。
- [ ] 红灯确认原实现出现快请求拒绝或资源等待无隔离。
- [ ] 增加可配置的稳定数据源执行上限、等待人数/期限、测试子额度与正式保留额度。许可随实际请求快照和连接生命周期归还；超时、取消、退役及异常路径都必须释放。
- [ ] 保留四通道和总资源上限，池大小通过运行配置设置；默认不扩大原池。配置之间校验合理性，不能让单数据源等待者长期占满正式通道。
- [ ] 复验池耗尽、锁等待、超时、取消、旧修订池退役，检查连接/许可无泄漏。修正池统计 max/total 区别。
- [ ] 先规格审查，再质量审查；根代理独立复跑专项，提交本批。

## Task 2: 结果读取预算

**Files:** 新增 `sql/ResultBudget.java` 等聚焦预算类，修改 `sql/JdbcSqlSession.java`、`sql/ScriptExecutor.java`、必要的 `sql/SqlSession.java`、`contract/ResponseRenderer.java`、`workflow/WorkflowEngine.java`，新增预算单测和真实 PG 测试。

- [ ] 先写真实 PG 回归：大 text/json/array、多个各自不过限的结果累计越限、写后查询越限，验证没有业务提交且正常请求随后可用。
- [ ] 红灯确认现实现只按行数限制，预算场景未拒绝。
- [ ] 引入每请求独立的单字段/单结果/累计读取预算；按读取过程检查，限制 JSON/数组转换节点/深度，异常进入现有回滚路径。
- [ ] 设置有限 fetchSize，并验证驱动接收预算在大字段 Java 对象创建前生效。驱动硬保护可能破坏协议连接时，销毁该连接并保留无法确认回滚时的 unknown，不伪造回滚成功；真实库另行验证无提交及连接清理。
- [ ] 普通多语句只保留最后实际结果集的完整行和各步摘要；不得把最后空结果集错当作没有结果，也不得丢失 workflow 仍依赖的结果。
- [ ] 在提交前对最终响应做有限序列化校验，不能完整分配后才查大小。保留当前响应格式和 Groovy 解释器。
- [ ] 复跑混合读写、空 RETURNING、测试预览、Groovy、workflow 与真实 PG 预算专项，审查后提交本批。

## Task 3: 慢响应客户端

**Files:** `http/` 响应保护类、`contract/ContractServer.java`、`bootstrap/web/` 兼容保护；新增 raw socket 与真实 PG 回归。

- [ ] 先写回归：客户端发送完整请求后不读大响应，服务应在独立写出期限内结束发送并释放容量；同时另一正常请求可用。
- [ ] 红灯确认原统一响应期限不能及时恢复。
- [ ] 保持 SQL 总执行期限不变，在最终响应生成/发送阶段单独计时；限制同时发送响应的总字节与数量，超时关闭本次连接。
- [ ] 证明跨线程关闭可以解除实际写阻塞；定时任务和许可只在实际退出后清理，不能只在定时器上减少计数掩盖泄漏。
- [ ] 业务提交与响应交付分别处理。提交后断链不重放 SQL，不宣称回滚；响应已发送部分内容后只断开连接。
- [ ] 真实 PG 验收只产生一次业务写入、正常长 SQL 不被写出期限中断、慢客户端下载结束后名额/内存恢复；兼容入口增加相应覆盖。
- [ ] 规格/质量审查并独立复跑后提交本批。

## 最终验收和交付

- [ ] 全部后端测试与打包；同条件优化后采样，并与基线报告一并保留。数据只说明本机隔离场景，不外推生产 QPS。
- [ ] 更新 `docs/项目现状.md`、`docs/计划索引.md` 和验收记录，写明参数、命令、用例、结果、未验证项、风险及提交。
- [ ] 核对主目录其他会话改动仍保留；不自动将冲突共享文件覆盖进主目录。若整合可安全执行，先验证整合结果再交付。
- [ ] 确认本次临时 PG、压测 JVM 和测试服务退出；本任务不启动屏幕控制或浏览器。
