# 阶段3 Tess 验收

- **时间**：2026-10-09 12:36–12:42（Asia/Taipei，CST / UTC+8）
- **测的人**：Tess（执行器，用户 义康 杨）
- **工程**：`/home/box/lp/lingye`
- **约束声明**：只验收、不改产品代码、不改测试断言来过关、不 git commit、未动 postgres `postmaster.pid`；报告脱敏无密码；写操作用 `staff_id≥900` / 临时表 `tess_s01_probe`（测完已 DROP）；员工查询 by-id SQL 测后已还原并与测前一致。

## 环境

| 项 | 值 |
| --- | --- |
| 18080 | 旧 Main/ContractServer（阶段3 代码）；演示正式调用可用 |
| 18081 | Spring Boot；`GET /actuator/health` → `{"status":"UP"}`；`/api/admin/infra/info` → `phase=3-core-migration` |
| 16332 | 演示 PG（未重启）；库 `lingye_demo` / 元库 `lingye_meta` |
| 员工查询 appId | `59bf1f20-e5f4-41c2-a839-ac5d069dccab`（code=`staff_query`） |
| by-id | `f4429a25-d22e-43c9-a482-8ea13cb0f157` path `/staff/by-id` |
| 数据源 | `0a6ce4be-431e-4991-a77e-be7805f23aa7`（本机演示库，status=connected） |
| Maven | `/home/box/.m2/wrapper/dists/apache-maven-3.9.9/3477a4f1/bin/mvn` |
| 旁证单测 | `AffectedRowsGuardTest` 4、`ParamBinderTest` 3、`ContractFlowTest` 1、`ContractOptimizeTest` 1 → 均 Failures=0 |

> 说明：18080 与 18081 各持一份 JSON Platform 内存态；目录文件若无持久化 `revisionId`/`publishedSnapshot`，两进程加载后 revisionId 会不同。本验收写操作统一走 **18080**，避免双写打架。正式 by-id 两端均可查到张三。

## 逐项结果

| # | 项 | 结论 |
| --- | --- | --- |
| 1 | S01 写入上限 | **通过** |
| 2 | 草稿/测试不改线上（S04） | **通过** |
| 3 | S05 参数校验一致 | **通过** |
| 4 | S06 事务状态 | **通过** |
| 5 | S03 发布门禁 | **通过** |
| 6 | S02 invalidate（后端） | **通过**（前端输入即调标待阶段4） |
| 7 | 迁移核对 | **通过** |
| 8 | 双端口 | **通过** |

---

### 1. S01 写入上限 — **通过**

**期望**：`maxAffectedRows=1` 时，普通 DML 超限 / RETURNING 用结果行超限 / 写入 CTE（`UNRELIABLE`）均不得 formal commit；行为符合 `AffectedCountMode`。

**旁证（单测）**

```text
mvn -Dtest=AffectedRowsGuardTest test
Tests run: 4, Failures: 0, Errors: 0, Skipped: 0
```

**复现 A — 本机 ScriptExecutor formal=true + 实库**（临时表 `tess_s01_probe` id=9001..9003，非产品代码）

1. 建表并插入三行 `v=0`。
2. 对下列 SQL 分别 `ScriptExecutor.execute(..., maxAffectedRows=1, formal=true)`：
   - plainDml：`UPDATE tess_s01_probe SET v = 1 WHERE id IN (9001,9002,9003)` → mode=`JDBC`
   - returning：`... RETURNING id` → mode=`RESULT_ROWS`
   - writeCte：`WITH u AS (UPDATE ... RETURNING id) SELECT count(*)::int AS n FROM u` → mode=`UNRELIABLE`
3. 查库 `SELECT id,v FROM tess_s01_probe`。

**实际结果 A**

| CASE | mode | ok | committed | jdbcCommit | after v |
| --- | --- | --- | --- | --- | --- |
| plainDml | JDBC | false | false | 0 | 全 0 |
| returning | RESULT_ROWS | false | false | 0 | 全 0 |
| writeCte | UNRELIABLE | false | false | 0 | 全 0；err 含「无法可靠统计…已拒绝并回滚」 |

**复现 B — live HTTP formal（临时接口，测完已删）**

1. `POST /api/apps/{walk_test}/endpoints`：`UPDATE tess_s01_probe SET v = 1 WHERE id >= :min_id::int`，`maxAffectedRows=1`。
2. `POST .../test` payload `{"min_id":"9003"}`（影响 1 行）→ passed → `POST .../publish`。
3. 正式：`POST http://127.0.0.1:18080/api/open/walk_test/tess/s01-overlimit` body `{"min_id":"9001"}`（本应影响 3 行）。
4. 查库；再 `DELETE` 临时接口；`DROP TABLE tess_s01_probe`。

**实际结果 B**

- 正式 HTTP **400**，body `message=超过的是写入影响行数`。
- 库中 `9001/9002/9003` 的 `v` 仍为 **0**（formal 未提交）。
- CTE 经测试 API 覆盖写：`outcome=failed`，`rolledBack=true`，`transactionStatus=rolled_back`，文案「写入 CTE 等结构无法可靠统计影响行数，已拒绝并回滚」；库仍全 0。

---

### 2. 草稿/测试不改线上（S04）— **通过**

**复现**

1. 备份 by-id 原 SQL。
2. `PUT /api/apps/.../endpoints/{by-id}`：SQL 末尾追加 `-- tess-s04-probe`。
3. 观察 PUT 响应字段；再 `POST /api/open/staff_query/staff/by-id` `{"staff_id":"1"}`。
4. 还原 SQL → 重测 → 再发布。

**实际结果**

| 字段 | 改 SQL 后 |
| --- | --- |
| `published` | `true` |
| `willUnpublish` | `false` |
| `draftDiffersFromPublished` | `true` |
| `testStatus` | `untested`（新修订） |
| `publishedRevisionId` | 仍为改前修订 |

- 正式调用仍返回张三（走 `publishedSnapshot` 旧 SQL）。
- 测后 SQL 已还原：`sql_restored=True`，`draftDiffersFromPublished=false`，已重新 test+publish。

---

### 3. S05 参数校验一致 — **通过**

同一 by-id 参数定义（`staff_id` string required），测试 `/test` 与正式 `/api/open` 对 **缺参 / null / 类型（数字）** 业务文案一致（管理 API HTTP 外形与开放 API 不同属契约允许）。

| 场景 | 测试 `/test` | 正式 `/api/open` |
| --- | --- | --- |
| 缺参 `{}` | outcome=failed，message=`缺少参数 staff_id`，transactionStatus=`not_started`，HTTP 200 | message=`缺少参数 staff_id`，HTTP **400** |
| null `{"staff_id":null}` | 同上「缺少参数 staff_id」 | 同上，HTTP 400 |
| 类型 `{"staff_id":1}`（声明 string） | message=`参数类型不对：staff_id` | 同上，HTTP 400 |

旁证：`ParamBinderTest` 3/3 通过。

---

### 4. S06 事务状态 — **通过**

**复现 / 实际**

1. 成功测试 by-id：`POST .../endpoints/{by-id}/test` `{"payload":{"staff_id":"1"}}`  
   → `outcome=passed`，`committed=false`，**`rolledBack=true`**，**`transactionStatus=rolled_back`**（未仅靠 outcome 推断）。
2. 失败回滚（请求体覆盖坏 SQL，draft=true 不污染已保存）：  
   `sql=SELECT no_such_col FROM bfm_staff WHERE staff_id = :staff_id::numeric`  
   → `outcome=failed`，`committed=false`，**`rolledBack=true`**，**`transactionStatus=rolled_back`**。
3. 校验阶段未开事务：缺参 → `transactionStatus=not_started`，`rolledBack=false`（与真实一致）。

---

### 5. S03 发布门禁 — **通过**

**复现 / 实际**

| 步骤 | 结果 |
| --- | --- |
| 对当前修订重测后 `POST .../publish` | `ok=true`，`blocked=false`，`publishedRevisionId` = 当前 `revisionId` |
| 改 SQL 产生新修订（未测）再 publish | `blocked=true`，`blockReasons[0].code=TEST_REQUIRED` |
| 迁移遗留态：`testStatus=passed` 且 `testedRevisionId=null`（18081 内存仍为加载态）再 publish | `blocked=true`，**`TEST_REVISION_MISMATCH`**「测试结果不属于当前修订，不能发布。」 |

元库侧：`outcome=passed` 的 `ly_test_run` **= 0**；旧 passed 以 `migrated_needs_retest` 占位（5 条），不会自动视为已测通过。

---

### 6. S02 invalidate（后端）— **通过**（前端待阶段4）

**复现**

```bash
POST http://127.0.0.1:18080/api/datasources/0a6ce4be-431e-4991-a77e-be7805f23aa7/invalidate
# 以及 18081 同路径
GET  .../datasources/{id}
```

**实际结果**

- 响应：`status=connected`，**`invalidateApplied=false`**，message 含「生效状态未改动」。
- GET 后：`status=connected`，`invalidatedAt=null`（未打成 stale）。
- **待阶段4**：前端若仍「输入即调 invalidate」，后端已忽略对生效状态的破坏；显式作废走 `invalidate-active`（本次未测破坏性路径，以免污染演示库状态）。

---

### 7. 迁移核对 — **通过**

对照 `docs/改造/reports/migrate-apply.md`，元库实查（口令不入报告）：

| 项 | 报告（JSON→元库） | 实查 `lingye_meta` |
| --- | --- | --- |
| 应用 | 3 / 3 | 3 |
| 数据源 | 1 / 1 | 1 |
| 接口 | 5 / 5 | 5 |
| 已发布路由 | 5 / 5 | 5（`ly_active_route`） |
| outcome=passed 的 test_run | 0 | **0** |
| migrated_needs_retest | （需重测 5） | **5** |

报告路径：`docs/改造/reports/migrate-apply.md`、`migrate-dry-run.md`。凭证为 cipher/secret_ref，未写入本验收文。

---

### 8. 双端口 — **通过**

| 检查 | 结果 |
| --- | --- |
| 18080 正式 by-id `staff_id=1` | HTTP 200，`code=0000`，`staff_name=张三` |
| 18081 actuator health | `UP` |
| 18081 正式 by-id 同请求 | HTTP 200，张三 |
| 18081 infra | `phase=3-core-migration` |

## 迁移核对（汇总）

与 apply 报告一致：apps 3、sources 1、endpoints 5、routes 5、`passed` test_run 0；5 个员工查询接口列为需重测。JSON 目录仍为 Boot/Main 管理写路径主源（交付说明已知限制）。

## 总体结论

**建议进入阶段4。**

理由：

1. P0 项 S01–S06 均以 **live API / 实库** 复现通过；S01 formal 超限未提交有 HTTP + 查库双证。
2. 迁移计数与「旧 passed 不自动 verified」成立。
3. 双端口演示可用，Boot health UP。

已知非阻断（与交付说明一致，建议阶段4跟进）：

- 前端 invalidate-on-input（S02 前端）仍可能存在。
- JSON 与元库双写/双进程内存 revision 不一致；完整修订仓储切流未完。
- S07 试调用 method、连接池/有界执行等 P1 未做。
- 双挂 18080+18081 期间，管理写请固定单端口，避免目录互相覆盖。

## 清理情况

| 项 | 状态 |
| --- | --- |
| 临时表 `tess_s01_probe` | 已 DROP |
| 临时接口 `/tess/s01-overlimit` | 已 DELETE |
| 员工 by-id SQL | 已还原为测前原文；已重测并发布；`draftDiffersFromPublished=false` |
| staff_id 1–5 | 未删；抽查仍为张三…陈七 |
| 产品代码 / 测试断言 | 未改 |
| git commit | 未做（工程目录无 `.git`） |
| `postmaster.pid` / PG 进程 | 未动 |

