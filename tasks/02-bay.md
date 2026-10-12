# Bay：后端，数据源和 SQL 执行

交给：灵页后端 Bay
状态：已按 tasks/03-fin.md 的契约实现。未改 01-tess-验收.md，未改 03-fin.md，未提交 Git。

范围：
- 数据源：新增、编辑、测试连接、保存、查看。PostgreSQL 12 及以上。密码不明文、不进日志。连上即可保存。
- SQL：正确拆句（字符串和注释里的分号不算）。命名参数绑定，不拼接。同一连接、同一事务、按顺序。一句失败就回滚。
- 可配置：超时、返回条数、写入影响行数。超限要报明是哪一项。
- 写请求结果无法确认时返回“未知”，禁止自动重试。
- 拒绝：DDL、脚本里的 BEGIN/COMMIT/ROLLBACK、没有 WHERE 的 UPDATE/DELETE、GET 里的写入、嵌套 JSON 当 SQL。
- 页面契约：应用、接口、测试整份脚本、发布门禁、数据源。发布不返回调用地址，不做审核。

不要做页面。不要改测试来通过。参考代码只读：/home/box/lp/src-959b128。代码放在 /home/box/lp/lingye，先不提交 Git。

## Bay 回执（2026-10-08 20:55，台北 UTC+8）

上一份 20:20 回执作废。验收条目仍不改。后端按 03-fin.md 第 32 行到文末的形状提供 HTTP。

怎么跑：

```
/home/box/.m2/wrapper/dists/apache-maven-3.9.9/3477a4f1/bin/mvn -f /home/box/lp/lingye/server/pom.xml test
```

环境变量 `LINGYE_PORT`（默认 18080）、`LINGYE_DATA`（默认 /home/box/lp/lingye/data）。入口 `com.lingye.server.Main` 只挂契约路由。

### 测试结果（真实）

2026-10-08 20:55 左右整库 `mvn test`：Tests run: 18, Failures: 0, Errors: 0, Skipped: 0。BUILD SUCCESS。

- ContractFlowTest 1：契约形状。committed 恒 false；一句失败 rolledBack true 且后句 skipped；limitExceeded 分别为 maxReturnRows / maxAffectedRows / timeout，message 写明是哪一项；写超时且回滚失败时 outcome 与该句 status 都是 unknown，execute 只进入 1 次；发布三句原文且响应没有 url；删除有引用 409，force 后 deleted true；目录文件和 audit.log 不含测试口令。
- ContractPgTest 1：本机临时 PostgreSQL 16。POST .../test 跑需求说明书第八节 WITH 原文，返回列只有 manualrecovery，值为 1，单句 success，committed false，rolledBack false。同一条测试接口再执行 INSERT，库里 lingye_probe 仍是 0 行（测试事务回滚，没有提交）。响应和 catalog、audit.log 都没有口令。
- PgLocalTest 1：同一套引擎对正式调用提交、测试不落库、版本登记 16 而不是 12。
- SqlTextTest 4、ScriptPolicyTest 3、ScriptExecutorTest 4、BackendFlowTest 3、HttpApiTest 1：拆句、`:staffId::numeric`、拒绝规则、旧目录接口。

### 已实现路径

页面契约（Main 实际对外）：

- GET/POST /api/apps，GET/PUT/DELETE /api/apps/:appId（DELETE 204）
- GET/POST /api/apps/:appId/endpoints
- GET/PUT/DELETE /api/apps/:appId/endpoints/:endpointId（DELETE 204）
- POST /api/apps/:appId/endpoints/:endpointId/test
- POST /api/apps/:appId/endpoints/:endpointId/publish
- GET/POST /api/datasources
- POST /api/datasources/test-connection
- GET/PUT /api/datasources/:id
- POST /api/datasources/:id/invalidate
- GET /api/datasources/:id/references
- DELETE /api/datasources/:id 与 ?force=true

代码：

- server/src/main/java/com/lingye/server/contract/Platform.java
- server/src/main/java/com/lingye/server/contract/ContractServer.java
- server/src/main/java/com/lingye/server/Main.java
- server/src/main/java/com/lingye/server/sql/（拆句、绑定、策略、执行）
- server/src/main/java/com/lingye/server/datasource/（连接、AES-GCM、审计、版本登记）
- 测试：server/src/test/java/com/lingye/server/contract/ContractFlowTest.java、ContractPgTest.java，以及 sql、datasource、api 下原有测试

WITH：`:staffId::numeric` 先被认成命名参数 staffId，`::numeric` 原样留在 SQL，变成 `?::numeric`。参数只有 staffId、orderId。payload 用本次请求的 7 和 9，配置示例 999 不写进 SQL。整段 WITH 是一句只读。

发布原文：未测「整份脚本还没测过，不能发布。」未通过「整份脚本没有测试通过，不能发布。」未知「上次测试结果未知，不能发布。」通过「整份脚本已通过，发布门禁打开。调用地址和审核还没收到，这里不继续做。」没有调用地址字段，没有审核。

测试连接成功才把数据源记成 connected；没测过保存是 untested；连接信息变化或 invalidate 后是 stale，重新测成功再保存才回到 connected。口令只存密文。查询响应没有 password。

### 对不上契约 / 还没覆盖的缺口

- 没有 PostgreSQL 12 的二进制。12 不会被标成兼容。实际连上并跑通的是本机临时 PostgreSQL 16。
- 「写请求超时或断线且不能确认是否提交」是用假会话模拟的：写已经发出，回滚失败，或正式调用的 commit 抛错。没有在活着的库上把进程杀掉制造一次真实的未确认提交。不自动重试，attempts 为 1。
- 页面没有正式调用入口，所以契约 HTTP 没有「提交成功」的路由。引擎里 formal=true 会在全部成功后提交，只被 PgLocalTest 用到。
- 测试成功时响应 rolledBack 是 false，和契约示例一致；事务本身仍然 rollback，不 commit。ContractPgTest 看到插入没有留下。
- 成功时 message 是空字符串，和契约 JSON 示例一致。超限时 message 才写「超过的是执行超时 / 返回条数 / 写入影响行数」。
- 语句对象多了 kind（read/write），数据源多了 connectedAt。契约没有禁止多字段。
- 旧的 /api/data-sources、/api/interfaces 仍留在 LingyeServer，给原有测试用。Main 不再挂它们。
- 不做页面，不返回调用地址，不做审核。未改 01-tess 的「实际」栏，未改 03-fin.md。未 git。
