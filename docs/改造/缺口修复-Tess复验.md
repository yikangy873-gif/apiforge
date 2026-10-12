# 缺口修复 Tess 复验（乐观锁 · 历史回退 · unknown）

## 总体结论

| 项 | 结论 |
| --- | --- |
| 1. 乐观锁 `409 VERSION_CONFLICT` + 双 publish 幂等 | **通过** |
| 2. 历史 revision rollback | **通过** |
| 3. unknown 可测（单测夹具） | **通过** |

**总建议**：三项在 **18081** 均达验收点；可合入演示。给 Fin 的提醒仍有效：PUT 须带 `rowVersion`；18081 Spring 错误体中服务端版本在 **`details.rowVersion`**（ContractServer / 单测路径为顶层 `rowVersion`，形状略异但字段可读）。unknown 勿在演示 PG 实机造障。

---

## 环境

| 项 | 值 |
| --- | --- |
| 工程 | `/home/box/lp/lingye` |
| 验收端口 | **18081**（`GET /actuator/health` → `UP`）；含本缺口新码 |
| 对照 | **18080 未重启 = 旧字节码**，本报告**不以 18080 失败作修复失败依据**；仅用其抽测正式 by-id 仍张三 |
| 员工查询 | appId `59bf1f20-e5f4-41c2-a839-ac5d069dccab`；by-id endpoint `f4429a25-d22e-43c9-a482-8ea13cb0f157`（`POST /staff/by-id`） |
| Maven | `/home/box/.m2/wrapper/dists/apache-maven-3.9.9/3477a4f1/bin/mvn -f /home/box/lp/lingye/server/pom.xml …` |
| 约束 | 只验收；未改产品代码；未改测试断言糊弄；未 git commit；未动 postgres 16332 / `postmaster.pid`；口令未入本文 |
| 说明依据 | `docs/改造/缺口修复-乐观锁与回退与unknown.md` |
| 测的人 | 灵页 Tess 执行器 |
| 时间 | 2026-10-09 13:55–13:57（Asia/Taipei，UTC+8） |

---

## 1) 乐观锁 — **通过**

### 期望

- GET 详情含 `rowVersion`
- 同 `rowVersion` 并发两 PUT（不同 SQL 注释）→ 一 HTTP 200、一 HTTP 409
- 409 体：`code=VERSION_CONFLICT`、`message`、服务端 `rowVersion`、`requestId`（体；头也可有）
- 双 publish 同修订幂等（两次 ok，同一 `publishedRevisionId`）
- 测完还原；正式 by-id 仍张三；`draftDiffersFromPublished=false`

### 复现步骤摘要

1. `GET …/endpoints/f4429a25-…` → `rowVersion=1`，SQL 原文已备份。
2. 连续两次 `POST …/publish`（当前已测修订）。
3. 同 `rowVersion=1` 并发 `PUT`：SQL 分别追加 `-- tess-gap-a` / `-- tess-gap-b`。
4. 观察 HTTP 码与 409 体；正式 `POST /api/open/staff_query/staff/by-id` `{"staff_id":"1"}`。
5. （与 §2 共用）rollback / 还原后重测再发布。

### 实际结果

**双 publish**

| | HTTP | ok | publishedRevisionId |
| --- | --- | --- | --- |
| 第 1 次 | 200 | true | `b2a13af7-82b9-4b84-bf9e-621f76531a27` |
| 第 2 次 | 200 | true | `b2a13af7-82b9-4b84-bf9e-621f76531a27`（相同） |

**并发 PUT**

| tag | HTTP | 摘要 |
| --- | --- | --- |
| b | **200** | `rowVersion` 1→2；新 `revisionId`；`testStatus=untested`；`draftDiffersFromPublished=true`；SQL 尾 `-- tess-gap-b` |
| a | **409** | 见下 |

**409 体摘录（脱敏）**

```json
{
  "code": "VERSION_CONFLICT",
  "message": "配置已被他人更新，请刷新后重试（期望 rowVersion=1，服务端=2）",
  "requestId": "8750abaf-8d62-4449-a184-4c3ba5d628f9",
  "field": "rowVersion",
  "details": { "rowVersion": 2 }
}
```

- 响应头：`X-Request-Id` 与体 `requestId` 一致。
- **形状说明**：18081 Spring `GlobalExceptionHandler` 将服务端版本放在 **`details.rowVersion`**；Bay 说明示例 / `ContractServer` 单测为顶层 `rowVersion`（`body.putAll(details)`）。验收所需信息均在体中可读，判 **通过**。
- 正式调用（PUT 后、线上快照未变）：HTTP 200，`staff_name=张三`。

---

## 2) 历史 rollback — **通过**

### 期望

- 改配置产生历史 → `GET …/revisions` 有列表
- `POST …/rollback` `{"revisionId":"历史id"}` → **新草稿**（新 `revisionId`、`testStatus=untested`）；线上 `publishedSnapshot` 不变（正式仍旧行为）
- 测完清理；员工正式仍张三

### 复现步骤摘要

1. 上节并发 PUT 已产生历史（归档变更前修订）。
2. `GET http://127.0.0.1:18081/api/apps/59bf1f20-…/endpoints/f4429a25-…/revisions`
3. `POST …/rollback`，`revisionId` = 历史 `b2a13af7-…`（非当前草稿）
4. 核对新草稿字段 + 正式 by-id；再 `test` → `publish` 收尾

### 实际结果

**revisions 列表（PUT 后）**：HTTP 200，2 条（摘录）

| revisionId | published | currentDraft |
| --- | --- | --- |
| `b2a13af7-82b9-4b84-bf9e-621f76531a27` | true | false |
| `a6fc497e-2f36-4163-bef3-71bd4436a1e7` | false | true |

**rollback**

| 字段 | 值 |
| --- | --- |
| HTTP | 200 |
| 新 `revisionId` | `1c6eab3d-2ed3-4448-becf-fd5d12e7ed63`（≠ 历史 id） |
| `testStatus` | `untested` |
| `publishedRevisionId` | 仍为 `b2a13af7-…`（**线上不变**） |
| SQL | 已回到无探针注释的原文 |
| 正式 by-id | 200，张三 |

可选抽测：rollback 后 `POST …/test` `payload.staff_id=1` → `outcome=passed`；`POST …/publish` → `ok=true`，`publishedRevisionId` = 新修订。

---

## 3) unknown — **通过**（单测，未破坏演示 PG）

### 期望

- 存在 `FaultySession` / `UnknownTransactionTest` 且绿
- 跑指定 mvn 测试；记录测名与 Tests run / Failures
- **不**在演示库杀连接造 unknown

### 命令

```bash
/home/box/.m2/wrapper/dists/apache-maven-3.9.9/3477a4f1/bin/mvn \
  -f /home/box/lp/lingye/server/pom.xml \
  -Dtest=UnknownTransactionTest,OptimisticLockAndRollbackTest,ContractFlowTest test
```

### 实际结果

| 类 | 通过测名 | run / fail / err / skip |
| --- | --- | --- |
| `UnknownTransactionTest` | `testModeRollbackFailsYieldsUnknown`；`formalCommitUnconfirmedYieldsUnknown`（夹具 `FaultySession`） | 2 / 0 / 0 / 0 |
| `OptimisticLockAndRollbackTest` | `rowVersionConflictReturns409`；`concurrentPutWithSameRowVersionOneWinsOneConflicts`；`historicalRevisionRollbackBecomesNewDraft`；`dualPublishSameRevisionIdempotent` | 4 / 0 / 0 / 0 |
| `ContractFlowTest` | `pageContractCoversSourcesEndpointsPublishAndScriptRules`（内含 `session.mode=unknown` → `outcome/transactionStatus=unknown` + 发布门禁） | 1 / 0 / 0 / 0 |

**汇总**：`Tests run: 7, Failures: 0, Errors: 0, Skipped: 0` — **BUILD SUCCESS**。未触碰 16332 / `postmaster.pid`。

---

## 清理情况

| 项 | 状态 |
| --- | --- |
| by-id SQL | 已无 `-- tess-gap-*`；与验收前原文一致 |
| `testStatus` | `passed` |
| `draftDiffersFromPublished` | `false` |
| `publishedRevisionId` | 与当前草稿修订对齐（重测发布后） |
| 正式 by-id 18081 | HTTP 200，`code=0000`，`staff_name=张三` |
| 正式 by-id 18080 抽测 | HTTP 200，张三 |
| 临时接口 / 临时应用 | 未新建（全程用员工 by-id）；无额外删除项 |
| staff_id 1–5 | 未删改 |
| git | 无 commit |
| 产品代码 / 测试断言 | 未改 |

---

## 时间

- 开始：2026-10-09 13:55（Asia/Taipei）
- 结束：2026-10-09 13:57（Asia/Taipei）
