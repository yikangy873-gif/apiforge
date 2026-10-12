# 缺口修复：乐观锁 · 历史回退 · unknown 可测

- **时间**：2026-10-09（Asia/Taipei）
- **执行**：Bay（自写 Java，未用 Codex）
- **工程**：`/home/box/lp/lingye`
- **依据**：阶段5 已知限制 1–3；`03-接口契约.md`；阶段3 交付说明
- **约束**：无 git commit；未改测试断言糊弄；口令不入文档；未动 PG 16332 / `postmaster.pid`；未改前端

## 1. 乐观锁 `409 VERSION_CONFLICT`

### 行为

| 项 | 说明 |
| --- | --- |
| 字段 | 接口详情/列表返回 `rowVersion`（long，自 1 起） |
| PUT | `PUT /api/apps/{appId}/endpoints/{id}` 体可带 `rowVersion`（或 `row_version`） |
| 匹配 | 与服务端一致 → 保存成功，`rowVersion` **+1** |
| 冲突 | 不一致 → **HTTP 409**，`code=VERSION_CONFLICT`，`message` 清晰，`rowVersion`=服务端当前值，`requestId` 有（头+体） |
| 缺省 | **未传** `rowVersion` 仍接受（兼容旧前端），但仍会递增；**无冲突检测** |
| 并发 | `updateEndpoint` 同步；同 `rowVersion` 双 PUT → 一 200、一 409 |
| 双 publish | 同修订仍幂等（两次 `ok`，同一 `publishedRevisionId`） |

### 证明

- 单测 `OptimisticLockAndRollbackTest.rowVersionConflictReturns409`
- 单测 `concurrentPutWithSameRowVersionOneWinsOneConflicts`
- 单测 `dualPublishSameRevisionIdempotent`
- 18081 实机：`GET …/endpoints` / 详情含 `rowVersion`

### 错误体示例（18080/18081 一致）

```json
{
  "code": "VERSION_CONFLICT",
  "message": "配置已被他人更新，请刷新后重试（期望 rowVersion=1，服务端=2）",
  "field": "rowVersion",
  "rowVersion": 2,
  "requestId": "…"
}
```

## 2. 历史 revision rollback

### 行为（JSON Platform = 18080/18081 共用，两边一致）

| 项 | 说明 |
| --- | --- |
| 归档 | 配置变更 / 发布时把修订写入 `revisionHistory`（不可变快照，上限 50） |
| 列表 | `GET /api/apps/{appId}/endpoints/{id}/revisions` |
| 回退 | `POST …/rollback` 体 `{"revisionId":"<历史>"}` |
| 结果 | **新草稿**（新 `revisionId`，`testStatus=untested`）；历史快照不改写；**线上 publishedSnapshot 不变** |
| 后续 | 再测 → 再 publish |
| 无 `revisionId` | 兼容旧行为：当前已测草稿直接 `publish` |

旧拒绝文案「仅支持回退到当前草稿修订；历史修订请用元库。」**已废除**（JSON 路径即可回退历史）。

### 管理 API 调用示例

```bash
# 1) 看历史
curl -s http://127.0.0.1:18081/api/apps/{appId}/endpoints/{id}/revisions

# 2) 回退为新草稿（不碰线上）
curl -s -X POST http://127.0.0.1:18081/api/apps/{appId}/endpoints/{id}/rollback \
  -H 'Content-Type: application/json' \
  -d '{"revisionId":"<历史revisionId>"}'

# 3) 测试 → 发布
curl -s -X POST http://127.0.0.1:18081/api/apps/{appId}/endpoints/{id}/test -H 'Content-Type: application/json' -d '{…}'
curl -s -X POST http://127.0.0.1:18081/api/apps/{appId}/endpoints/{id}/publish
```

### 证明

- 单测 `historicalRevisionRollbackBecomesNewDraft`
- 演示建议走 **18081**（本轮已重启加载新码）；18080 仍为改前进程，需安全重启后才有同等行为

### JSON vs 元库

| | JSON Platform（现行管理 API） | 元库表 |
| --- | --- | --- |
| 历史回退 | **已实现**（`revisionHistory` 落 `contract-catalog.json`） | `ly_endpoint_revision` / `ly_release` 仍由迁移写入；完整仓储读写切流未做 |
| 乐观锁 | `Endpoint.rowVersion` | DDL 已有 `row_version`；运行时未切元库写路径 |

## 3. 提交不确定（unknown）可测

### 夹具（不碰演示 PG）

类：`com.lingye.server.sql.UnknownTransactionTest.FaultySession`（亦可用既有 `ScriptExecutorTest.FakeSession`）

| 注入 | 引擎结果 |
| --- | --- |
| 测试模式 + `rollback()` 返回 false（写入已发出） | `outcome=未知`，`transactionStatus=unknown` |
| 正式模式 + `commit()` 抛 `COMMIT_UNCONFIRMED` | 同上 |

单测：

- `UnknownTransactionTest.testModeRollbackFailsYieldsUnknown`
- `UnknownTransactionTest.formalCommitUnconfirmedYieldsUnknown`
- `ContractFlowTest` 管理 `/test` 路径：`session.mode=unknown` → `outcome=unknown` + `transactionStatus=unknown` + 发布门禁「上次测试结果未知」

### 如何复现（开发者）

```bash
/home/box/.m2/wrapper/dists/apache-maven-3.9.9/3477a4f1/bin/mvn \
  -f /home/box/lp/lingye/server/pom.xml \
  -Dtest=UnknownTransactionTest,ContractFlowTest test
```

**勿**在演示库杀连接 / 动 16332 造 unknown。未改 Tess 产品代码。

## 4. mvn test

```
Tests run: 38, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

（原约 32 → +`OptimisticLockAndRollbackTest` 4 + `UnknownTransactionTest` 2）

Maven：`/home/box/.m2/wrapper/dists/apache-maven-3.9.9/3477a4f1/bin/mvn -f /home/box/lp/lingye/server/pom.xml test`

## 5. 主要改动路径

- `contract/Platform.java` — `rowVersion`、`revisionHistory`、冲突检测、历史 rollback、`listRevisions`
- `contract/ContractServer.java` — 错误体 `code`；`GET …/revisions`
- `admin/AdminCompatController.java` — `GET …/revisions`
- `RuleException.java` — `versionConflict` / `resolvedCode`
- `bootstrap/web/GlobalExceptionHandler.java` — 细节/`blockReasons` 透出
- 测试：`OptimisticLockAndRollbackTest`、`UnknownTransactionTest`；`ContractFlowTest` 补 `transactionStatus`

## 6. 进程状态（本轮）

| 端口 | 状态 |
| --- | --- |
| 18080 | **未重启**（演示少打断）；旧字节码，无 VERSION_CONFLICT / 历史 rollback |
| 18081 | **已重启** pid 见 `scripts/start-boot.sh` 输出；含本缺口修复；health UP |
| 16332 | 未动；`postmaster.pid` 未碰 |
| 正式 by-id | 18080 抽测仍张三 |

复验 VERSION_CONFLICT / 历史 rollback：**优先 18081**。若要对齐 18080：仅杀 18080 的 java 后 `scripts/start-backend.sh`（勿动 PG）。

## 7. 给 Fin 的缺口（后端不改前端）

1. **保存 PUT 必须带 `rowVersion`**：从 `GET …/endpoints/{id}`（或列表）读取，原样放回 PUT 体；收到 409 时提示刷新详情后重试，勿静默覆盖。
2. **历史回退 UI**：可调 `GET …/revisions` 展示；`rollback` 成功后是**新草稿未测**，需引导用户测试再发布；勿假定 rollback 立刻切线上。
3. 未传 `rowVersion` 时后端仍 200（兼容），但无乐观锁保护——上线多管理员前请接好字段。

## 8. 交 Piper / Tess

请 Piper 派 Tess 按本文 §1–§3 在 **18081** 复验；unknown 以单测夹具为准，不要求演示库打出实机样本。
