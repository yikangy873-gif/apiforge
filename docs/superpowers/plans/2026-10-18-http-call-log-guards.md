# HTTP 返回链路与调用日志保护实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox syntax for tracking.

**Goal:** 在不缩短合法SQL执行期限、不改变业务和日志返回格式、不删除已有日志的前提下，限制慢客户端、慢日志磁盘和日志累计内存的影响。

**Architecture:** HTTP执行与响应写出分别计时，写出开始后才登记期限；保持现有JDK和Boot入口。调用日志保留既有失败降级和durable真实性，以稳定文件定位、按字节限制的驻留缓存、逐条筛选分页和单一有界持久化工作线程减少堆积；文件整理必须保留原日志归档，不能因新预算删除记录。

**Tech Stack:** Java21、现有JDK HttpServer与Spring Boot/Tomcat、Jackson、JUnit、真实临时PostgreSQL16。

## 范围、起点与保护

- 起点`main / 70b23f7`，已与GitHub同步。复用本任务已有工作树`/Users/yangyikang/.codex/worktrees/concurrency-resource-guards/lingye`，新分支`codex/http-call-log-guards`；保留shared-agent-phase1工作树及其他会话改动。
- 现有18080后端、5173前端、18180公共Agent、16332/18432数据库不用于功能/负载验收。全部业务SQL只在`IsolatedPostgres`新建随机端口集群与合成数据上执行。
- 不增加登录或审批、不改默认返回格式、AI模板、业务幂等或目录保存策略；不自动重放SQL。HTTP连接中断不能反推业务已回滚。
- 更正调查结论：`ScriptExecutor`/`WorkflowEngine`已在返回前关闭SqlSession，来源许可随之归还。慢日志主要拖住HTTP槽/响应内存，不能把原有关闭行为算作新收益。
- 日志单条完整返回、既有count/age查询窗口、模糊报文搜索、旧缺失responseBody与显式null、脱敏、跨进程写锁和恢复去重均保留。

## 验证命令与证据

所有后端命令统一前缀：

```sh
LANG=C LC_ALL=C JAVA_HOME=/Users/yangyikang/Library/Java/JavaVirtualMachines/jdk-21.0.12.1+1/Contents/Home LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -f server/pom.xml
```

末尾按任务加`-Dtest=具体测试类 test`；最终运行`clean verify`。命令输出保留在`/tmp/lingye-http-log-20261018/`，交付文档保存摘要和可重跑命令；不得并行在同一target运行两个Maven。

## Task 0：基线

- [x] 核对Git、主目录与工作树、实际监听PID，读取项目现状/计划索引及技能。
- [x] 在未改生产代码的70b23f7运行`HttpTransportTest,HttpConcurrencyTest,BootHttpConcurrencyTest,DurableCallLogStoreTest,CallLogDurabilityTest,CallLogResponseTest,IndependentCallLogTest`：54项，0失败/错误/跳过，42.342秒。原始`baseline-targeted.log`。
- [x] 独立核对JDK/Tomcat写阻塞与关闭实现、日志持久化/查询合同，明确本次的真实保护边界。

## 第一批：HTTP写出和过载响应

**Files:** `http/HttpTransport.java`、新增`http/ResponseWriteDeadline.java`等小型工具、`contract/ContractServer.java`、`bootstrap/web/RequestAdmissionFilter.java`、新增Boot响应序列化/网络关闭适配；测试位于`http/`和`contract/`。

- [x] 先补原生Socket RED：小接收窗口不读合法大响应，证明实际占住HTTP槽；短写期限过后同lane快速请求恢复。JDK、Boot两个入口均验证。
- [x] 补真实PG长SQL：持锁时间超过写期限数倍，解除锁后正常返回，证明写期限不包含SQL。观察连接/事务归还，无SQL重放。
- [x] 补过载RED：先占满lane，第二个POST先发完整headers，稍后才发预算内普通body，要求完整429、原有code/requestId及正常EOF；原实现提前关闭已复现reset/不完整响应。
- [x] 补partial/超大/持续发送请求的有界清理；这些超预算连接允许EOF/reset，但不得进入SQL或无限drain。
- [x] 为每次真正响应写出登记独立正数期限，覆盖JSON序列化、headers、body和flush。完成立即取消；取消和超时动作串行，不能迟到中断后续请求。
- [x] JDK保留覆盖3600秒SQL的maxRspTime；超时仅打断当前写出。Boot薄适配捕获不可池化的原生SocketChannel，关闭channel后由正常容器栈回收。
- [x] 429写完正文后按字节/时间预算丢弃请求体，再关闭；drain进一步收紧原写截止时间，保持隐藏drain关闭，避免慢上传无限等待。
- [x] 复验keepalive、正常完成/超时竞态、关闭服务时慢写，确认定时器、清理任务和HTTP槽无泄漏；规格/质量审查无阻断，根代理独立49项通过后提交本批。

## 第二批A：日志累计内存与原日志保护

**Files:** `store/DurableCallLogStore.java`及聚焦的新定位/预算类、`contract/Platform.java`的日志查询；新增`DurableCallLogMemoryTest`、小堆子进程入口和真实PG日志回归。

- [x] 先补小堆RED：原始合法journal大于子JVM堆，读取limit1及末条报文模糊匹配；新实现须完整返回、total准确，不能截断字段。
- [x] 先补整理RED：小count触发文件整理后，活动和归档合计可恢复所有原记录，当前count/age查询窗口保持。
- [x] 改为轻量有界locator索引和按实际编码字节计费的缓存，超大旧单条不缓存但完整读取；不得把整个journal全量Map常驻。
- [x] Store增加逐条筛选分页，Platform查询只复制命中页并准确count；原直接Map/List接口保持脱离副本语义，不用会丢调用方修改的lazy容器替代。
- [x] HTTP管理查询若整页对象仍超过保护预算，单独内部流式输出同形JSON、逐条释放；直接Map API的固有整页体积必须如实记录，不能声称整个JVM有精确硬上限。
- [x] 日志定位必须跨文件整理稳定：替换活动journal前安全保留旧generation归档；归档失败则保留原文件并放弃整理，禁止先替换后补归档。
- [x] 覆盖查询/整理竞争、跨JVM并发写、失败force、外来未确认记录、旧迁移原字节、损坏完整行不截断及显式null；审查、独立复跑后提交。

## 第二批B：慢磁盘隔离与有界待落盘记录

**Files:** `store/DurableCallLogStore.java`的持久化调度、预算/状态、`contract/Platform.java`必要准入与状态，新增慢force和真实PG测试。

- [x] 先补首个force阻塞RED：启用latch后首append在有限等待内返回未确认，其他HTTP请求可服务；释放latch后完整落盘、去重且重启可读。
- [x] 单一worker只处理有界pending，不为每次调用提交无界任务；append/query/close不在调用线程绕回无限force。正常盘仍以完整force+目录force确认durable。
- [x] pending同时按条数/实际编码字节约束，status如实显示等待、丢失、预算及存储状态；已落盘记录不能被预算淘汰。
- [x] 新字节容量不足时优先在业务提交前准入/保留额度，避免提交后丢新增日志或伪报业务失败；明确现有日志故障降级合同与慢盘pending崩溃窗口，禁止声称内存队列可保证强持久。
- [x] 真实PG验证写入一次、慢force时无idle-in-transaction、正常请求可服务、长SQL仍成功、日志pending转durable与重启可读。关闭有限等待，OS force无法立即退出时如实暴露，不能声称已flush。
- [x] 不自动删除旧归档。提供必要活动/归档容量和可用空间状态；永久磁盘硬上限与归档清理政策仍需业务决定。
- [x] 规格/质量审查，独立复跑并提交。

## 最终交付

- [x] 完整后端`clean verify`、必要前端回归（不改源码时直接验证）、最终真实PG集成验收。
- [x] 同条件过载/慢读与日志小堆验证记录前后结果，机器/JVM/数据/并发模型固定，不承诺未测QPS。
- [x] 更新项目现状、计划索引、验收记录与配置/剩余风险，列明提交和复验命令。
- [ ] 安全整合本机main，按已有本机授权核对实际产物后更新开发服务；私有运行配置/日志原数据保持。远端同步按当前授权范围执行，不部署生产。
- [ ] 确认自有临时PG、测试JVM和测试服务退出，不启动屏幕控制或浏览器；工作树使用原生生命周期工具处理。
