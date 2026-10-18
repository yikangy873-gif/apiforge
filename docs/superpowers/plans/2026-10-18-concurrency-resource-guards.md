# 接口工厂资源隔离与内存保护实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [x]`) syntax for tracking.

**Goal:** 按用户指定第1、2、6项修复慢数据源互相拖累、结果读取内存缺预算、配置保存缺强制版本三个问题，每批独立测试和隔离 PostgreSQL 验收。

**Architecture:** 保留四通道及传输层总上限，按稳定数据源身份控制执行和有限等待，并预留正式调用容量。读取预算贯穿 JDBC、多语句、响应生成，提交前完成响应校验。配置编辑使用独立rowVersion，保存检查与持久化、发布证明与路由切换保留在同一元库事务。

**Tech Stack:** Java 21、JDK HttpServer、Spring Boot/Tomcat 兼容入口、HikariCP、pgjdbc 42.7.13、JUnit、临时 PostgreSQL 16。

---

## 基线和边界

- 开工时主目录已提交基线 `c4f6928`；当时其他会话的调用日志和前端改动随后提交为`a0b5df1`，本分支已通过Git合入保留。
- 实施目录 `/Users/yangyikang/.codex/worktrees/concurrency-resource-guards/lingye`，分支 `codex/concurrency-resource-guards`。
- 功能与负载验收仅连接测试代码新建的临时集群与合成数据。按已有授权本机更新后的健康检查只读管理API，不执行业务SQL。不得启停 16332/18432 上的既有数据库，不调用真实模型。
- 保留 SQL 与写入组合、JSON 参数、受限 Groovy、默认响应及测试后发布门禁。不开展幂等、目录增量持久化、慢客户端或解析缓存改造；保留现有目录全局锁。
- PostgreSQL 测试统一设置 `LANG=C LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin`，Java 21、Maven 3.9.9。
- 重要失败路径保持当前 transaction unknown 规则；不能用客户端超时推断业务回滚。

## Task 0: 基线证据

**Files:** `scripts/acceptance/ResourceConcurrencyBenchmark.java`、`docs/改造/2026-10-18-并发资源保护验收.md`。

- [x] 运行后端全套基线，保存原始输出及 JUnit 汇总；环境失败只修正命令环境后复验。
- [x] 制作可在基线和优化提交均运行的独立压测入口：临时 PostgreSQL、合成数据、相同 JVM/机器、同一请求模型，记录成功吞吐、成功延迟 p50/p95/p99、错误/拒绝、连接等待采样、堆峰值及 GC。
- [x] 记录物理目标数据库与数据源/修订池的关系；连接总量按每实例各池之和乘应用实例数计算，不声称本地准入等于跨实例分布式限流。

验证命令（在本任务工作树）：

```sh
LANG=C LC_ALL=C JAVA_HOME=/Users/yangyikang/Library/Java/JavaVirtualMachines/jdk-21.0.12.1+1/Contents/Home LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -q -f server/pom.xml test
```

## Task 1: 数据源隔离

**Files:** `server/src/main/java/com/lingye/server/datasource/`、`contract/Platform.java`；按实际入口需要修改 `contract/ContractServer.java`、`bootstrap/web/RequestAdmissionFilter.java`；新增专用单测和 `contract/DataSourceIsolationPostgresTest.java`。

- [x] 先写真实 PG 回归：同一慢数据源持续到达不应占满全部正式名额；另一数据源快查询仍成功。显式使用两个合成数据库/数据源，锁持有者由测试拥有。
- [x] 红灯确认原实现出现快请求拒绝或资源等待无隔离。
- [x] 增加可配置的稳定数据源执行上限、等待人数/期限、测试子额度与正式保留额度。许可随实际请求快照和连接生命周期归还；超时、取消、退役及异常路径都必须释放。
- [x] 保留四通道和总资源上限，池大小通过运行配置设置；默认不扩大原池。配置之间校验合理性，不能让单数据源等待者长期占满正式通道。
- [x] 限制TEST修订池占额、为冷正式保留一池预算；历史temporary TEST唯一单连接池，最小总预算10下两历史测试并行、当前正式可用；不扩大16总预算或8正式池。
- [x] 复验池耗尽、锁等待、超时、取消、旧修订池退役，检查连接/许可无泄漏。修正池统计 max/total 区别。
- [x] 先规格审查，再质量审查；根代理独立复跑专项，提交本批。

## Task 2: 结果读取预算

**Files:** 新增 `sql/ResultBudget.java` 等聚焦预算类，修改 `sql/JdbcSqlSession.java`、`sql/ScriptExecutor.java`、必要的 `sql/SqlSession.java`、`contract/ResponseRenderer.java`、`workflow/WorkflowEngine.java`，新增预算单测和真实 PG 测试。

- [x] 先写真实 PG 回归：大 text/json/array、多个各自不过限的结果累计越限、写后查询越限，验证没有业务提交且正常请求随后可用。
- [x] 红灯确认现实现只按行数限制，预算场景未拒绝。
- [x] 引入每请求独立的单字段/单结果/累计读取预算；按读取过程检查，限制 JSON/数组转换节点/深度，异常进入现有回滚路径。
- [x] 设置有限 fetchSize，并验证驱动接收预算在大字段 Java 对象创建前生效。驱动硬保护可能破坏协议连接时，销毁该连接并保留无法确认回滚时的 unknown，不伪造回滚成功；真实库另行验证无提交及连接清理。
- [x] 普通多语句只保留最后实际结果集的完整行和各步摘要；不得把最后空结果集错当作没有结果，也不得丢失 workflow 仍依赖的结果。
- [x] 在提交前对最终响应做有限序列化校验，不能完整分配后才查大小。保留当前响应格式和 Groovy 解释器。
- [x] 复跑混合读写、空 RETURNING、测试预览、Groovy、workflow 与真实 PG 预算专项，审查后提交本批。

## Task 3: 强制版本检查（原清单第6项）

**Files:** `contract/Platform.java`、`store/PostgresCatalogRepository.java`、版本与竞争测试；`frontend/src/types.ts`、`api/client.ts`、`views/DatasourcesView.vue`、`views/EditorView.vue`及测试由实际agy CLI修改。

- [x] 三类PUT先补缺失/非法版本400、旧版本409的失败用例；不可把缺省版本当作最新版本。
- [x] App、Source引入持久编辑rowVersion，Source的连接configVersion另保留；旧数据以已有关系列/安全初值读取。
- [x] 每次成功配置更新递增rowVersion；历史恢复也需当前rowVersion；连接失效使旧编辑版本失效。失败不递增。
- [x] 保留PG全局advisory事务锁，版本比较/更新在同一事务；本批不先行实施第5项增量保存或缩锁。
- [x] 双独立Platform/Repository连同一真实临时PG，三类实体同版本竞争仅一个成功、另409，重开验证版本持久。
- [x] 保存/发布竞争验证expectedRevisionId、测试证明、路由唯一与快照切换原子；调用只读到完整新或旧配置。
- [x] 前端发送读取时版本，409保留本地草稿与密码、不自动刷新版本后覆盖；原接口编辑冲突体验保留，应用不新增编辑页面。
- [x] 按测试驱动、规格/质量审查和根代理独立复跑后提交本批。

计划纠正（2026-10-18）：早先误把本Task写为原清单第3项慢客户端，核对用户明确授权后已停止；准备但未实施的测试移至本任务临时证据目录，未纳入交付。

## 最终验收和交付

- [x] 全部后端测试与打包；同条件优化后采样，并与基线报告一并保留。数据只说明本机隔离场景，不外推生产 QPS。
- [x] 更新 `docs/项目现状.md`、`docs/计划索引.md` 和验收记录，写明参数、命令、用例、结果、未验证项、风险及提交。
- [x] 核对主目录其他会话改动仍保留；主目录a0b5df1快进至311c6dd，无覆盖共享文件。前端639项与构建再次通过；最终后端产物逐字节核对后更新本机，管理身份/数量保留。
- [x] 确认本次临时 PG、压测 JVM 和测试服务退出；本任务未启动屏幕控制或浏览器，既有PG/公共Agent及供用户验收的应用服务保留。工作树已请求原生归档但仅返回queued，尚未确认回收，当前保留。
