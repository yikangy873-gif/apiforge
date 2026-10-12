# 缺口修复：Fin 前端（乐观锁 · 历史回退）

- **时间**：2026-10-09（Asia/Taipei）
- **执行**：Fin
- **工程**：`/home/box/lp/lingye/frontend`
- **依据**：`docs/改造/缺口修复-乐观锁与回退与unknown.md` §7

## 改了什么

1. **乐观锁 `rowVersion`**
   - 详情/列表类型增加 `rowVersion`；`EndpointInput` 更新时可带。
   - 保存 PUT（`updateEndpoint`）从详情带回 `rowVersion`；成功后以响应新值刷新本地。
   - HTTP 409 / `code=VERSION_CONFLICT`（或 `field=rowVersion`）：固定提示「配置已被他人更新，请刷新后重试」，并 `GET` 最新详情再允许编辑；不静默用旧版本覆盖服务端。

2. **修订历史回退**
   - `GET /api/apps/{appId}/endpoints/{id}/revisions`：编辑页「修订历史」展开加载。
   - `POST …/rollback` `{ revisionId }`：回退为**新草稿 untested**；提示需再测再发；线上 published 不变。
   - 当前草稿行不可回退；历史/线上快照可「回退为草稿」。

## 主要改动文件

- `src/types.ts` — `rowVersion`、`RevisionSummary`、`RollbackResult`
- `src/api/client.ts` — `listRevisions`、`rollbackEndpoint`、`readServerRowVersion`
- `src/open/call.ts` — `VERSION_CONFLICT_MESSAGE`、`ROLLBACK_DRAFT_NOTICE`、`isVersionConflict`、`withRowVersion`
- `src/views/EditorView.vue` — 保存冲突处理、修订历史 UI
- `src/open/call.test.ts` — 增测乐观锁/回退文案与判定

## 怎么自测

```bash
cd /home/box/lp/lingye/frontend && npm test && npm run build
```

手工（优先 **18081**，含 VERSION_CONFLICT / 历史 rollback；18080 演示勿杀）：

1. 打开已有接口 → 版本面板可见 rowVersion → 保存后版本 +1。
2. 另开窗口先保存一次，本窗再保存 → 应提示冲突并刷新为服务端最新配置。
3. 改配置保存几次 → 展开「修订历史」→ 对非当前草稿点「回退为草稿」→ 表单变为新草稿未测、线上标记不变 → 再测再发。

## 未改

- 不 git commit；不改后端契约；不碰 PG 16332 / `src-959b128`。
- 18080 演示进程可继续用（旧字节码时冲突/历史回退需 18081 验证）。
