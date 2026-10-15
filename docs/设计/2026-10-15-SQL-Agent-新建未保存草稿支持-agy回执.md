# SQL Agent 新建未保存接口草稿支持前端实施回执 (agy)

**日期**：2026-10-15  
**工作目录**：`/Users/yangyikang/.codex/worktrees/shared-agent-phase1/lingye`  
**分支**：`codex/sql-agent-conversation`  
**执行角色**：前端 agy CLI（后端与浏览器验收由 Codex 处理）  

---

## 1. 需求与协作约束核对

根据用户追加明确需求及第一阶段协作约束：
1. **新建未保存接口可用 SQL Agent**：未保存的全新接口（`endpoint` 为 `null`）可选择数据源并手选数据表，输入业务需求后由 AI 生成 SQL。
2. **应用到内存草稿，绝不自动保存**：AI 生成的提案应用时仅原子更新当前工作台内存表单（SQL、参数、示例、响应结构），绝不调用后端保存/发布/执行接口，最终由用户在工作台手动点击保存。
3. **内存草稿会话标识与独立路由映射**：
   - 前端采用 `draft:UUID` 作为未保存草稿的内部会话标识（`scope.endpointId`）。
   - API 层提供共用 path helper（`buildSqlAgentTaskBasePath`）：
     - 内存草稿标识（`draft:<UUID>`）：自动转换为 `/api/apps/{appId}/sql-agent/drafts/{draftId}/tasks` 及其子路径 `/{taskId}`、`/{taskId}/cancel`、`/{taskId}/validate`。
     - 已保存接口 ID（普通 ID）：继续走原路径 `/api/apps/{appId}/endpoints/{endpointId}/sql-agent/tasks`。
4. **草稿版本与提取适配**：
   - 未保存草稿的 `draft.rowVersion` 默认为 `0`。
   - `getEndpoint()` 允许为空，`extractDraftSubset(form, endpoint)` 适配 `endpoint` 为 `null` 或 `undefined`。
5. **门禁与轻提示重构（收尾精简）**：
   - 彻底移除原先「必须先在工作台手动保存接口草稿」的阻塞式门禁。
   - 不暴露内存/服务端等内部实现细节，避免“绝不会”等重措辞。
   - 标题精简为：**「无需先保存，可直接生成 SQL」**。
   - 说明精简为：**「生成后可预览并应用到当前草稿，确认无误后再保存。」**
   - `canGenerate` 仍严格校验数据源 (`datasourceId`)、启用状态及 CSRF Token (`enabled === true` 且非空 `csrfToken`)、业务需求或输入描述。
6. **始终符合标准的 RFC 4122 草稿 UUID 生成（收尾修复）**：
   - 淘汰原 `draft-Date-random` 伪随机格式，杜绝向后端发送非标准 UUID 导致路由失效或正则校验报错；
   - 优先级：优先使用 `crypto.randomUUID()`；当其不可用时回退至 `crypto.getRandomValues()` 构造标准 RFC 4122 v4 UUID（版本位 4，变体位 10xx）；
   - 环境若无 Web Crypto 支持，显式报错而非生成畸形路径，并在前端阻止发起非法网络请求。
7. **无 SQL 手选表生成能力**：在接口尚无任何 SQL 的情况下，仅凭手选数据表和需求描述即可成功发起生成并带入所选手选表。
8. **草稿变更与保存后失效保护**：
   - 用户在工作台修改内存草稿或参数后，旧提案立即判定为已过期（`isProposalExpired` 为 `true`），禁止直接应用。
   - 接口保存后（`props.endpoint` 取得真实 ID 与服务端版本），`switchScope` 自动触发，旧提案与会话立即清空失效。
9. **跨接口隔离与关闭重开保留**：
   - 同一新建编辑器生成稳定独立 UUID，抽屉关闭再重开时完整保留；
   - 切换不同接口或新建另一接口时，生成独立新 UUID，两个新接口之间任务、状态完全隔离互不串扰。
10. **红线遵循**：未触碰 `TableContextPanel.vue`、`DatasourcesView.vue`、后端代码与任何真实发布数据，未做 Git commit。

---

## 2. 修改明细

### 1. `frontend/src/api/sqlAgent.ts`
- **新增 RFC 4122 标准 UUID 生成器**：
  - `generateDraftUuid(): string`：
    1. 优先调用 `crypto.randomUUID()`；
    2. 回退使用 `crypto.getRandomValues(new Uint8Array(16))`，按 RFC 4122 规范写入版本号（`bytes[6] = (bytes[6] & 0x0f) | 0x40`）与变体（`bytes[8] = (bytes[8] & 0x3f) | 0x80`），格式化为 36 字符的标准小写 hex 字符串；
    3. 环境完全缺乏 Web Crypto 支持时显式抛出 `Error`，杜绝返回畸形路径。
- **新增路径辅助函数**：
  - `isDraftEndpointId(id: string): boolean`：判断标识是否为 `draft:` 前缀。
  - `parseDraftId(id: string): string`：解析去除 `draft:` 前缀后的纯 UUID。
  - `buildSqlAgentTaskBasePath(appId: string, endpointId: string): string`：统一路由构建器，将 `draft:UUID` 映射至 `/api/apps/{appId}/sql-agent/drafts/{draftId}/tasks`，已保存 ID 保持原 `/api/apps/{appId}/endpoints/{endpointId}/sql-agent/tasks`。
- **四个 Task API 统一接入**：
  - `createSqlAgentTask`：使用 `buildSqlAgentTaskBasePath(appId, endpointId)` 发起 POST 创建。
  - `getSqlAgentTask`：使用 `${buildSqlAgentTaskBasePath(appId, endpointId)}/${encodeURIComponent(taskId)}` 进行 GET 轮询。
  - `cancelSqlAgentTask`：使用 `${buildSqlAgentTaskBasePath(appId, endpointId)}/${encodeURIComponent(taskId)}/cancel` 发起 POST 取消。
  - `validateSqlAgentTask`：使用 `${buildSqlAgentTaskBasePath(appId, endpointId)}/${encodeURIComponent(taskId)}/validate` 发起 POST 验证。
- **草稿子集提取适配**：
  - `extractDraftSubset(form: EndpointInput, endpoint?: Endpoint | null)`：入参 `endpoint` 声明为可选或可空，`rowVersion` 兜底为 `endpoint?.rowVersion ?? 0`，`sql` 兜底为空字符串。

### 2. `frontend/src/sqlAgent.ts`
- **未保存草稿基线与快照计算**：
  - `captureSourceSnapshot`：使用 `ep?.rowVersion ?? 0` 与 `extractDraftSubset(f, ep)`。
  - `captureInputsBaseline`：始终提取 `draftSub`（即使 `ep` 为空），草稿变更时能精确触发基线差异检测。
  - `captureFullSnapshot`：`rowVersion: ep?.rowVersion ?? 0`，保障并发防竞态对比的完整性。
  - `executeCreateWithPayload`：构建来源快照时 `ep?.rowVersion ?? 0`。
- **`canGenerate` 逻辑放行未保存草稿**：
  - 通过 `effectiveEndpointId = currentScope.value.endpointId || ep?.id` 判定标识；
  - 仅在非草稿标识且 `ep?.id` 存在时要求 `ep.rowVersion !== undefined`；对于草稿标识即使 `ep` 为空亦允许通过；
  - 仍严格要求 `statusData.enabled === true`、非空 `csrfToken`、`form.datasourceId` 与需求文本。
- **`generateTask` 与 `applyProposal` 适配**：
  - `generateTask` 与 `applyProposal` 均以 `effectiveEndpointId` 判定标识存在，不再因 `!ep?.id` 提前中断；
  - `applyProposal` 成功后将 `configPatch` 回调给 `onApplySuccess` 应用到内存，不调用任何远端保存接口。
  - 严格保持深快照防冲突比对、提案过期判定、迟到丢弃与幂等重试机制。

### 3. `frontend/src/components/editor/SqlAgentDrawer.vue`
- **稳定草稿 UUID 状态管理**：
  - 引入 `generateDraftUuid`，维护 `activeDraftId` 与 `lastFormRef`；
  - `getStableDraftId(form)`：在同一个未保存表单实例下保持稳定标准 UUID；当检测到表单实例变更（切换到其他新接口）时重新生成新 UUID；若无标准 crypto 支持，保持空值避免畸形路由；
  - `resolvedEndpointId` 计算属性：当 `props.endpoint?.id` 存在时清空草稿 ID 并返回真实 ID；当为未保存草稿时返回 `draft:${draftId}`（无合法 UUID 时返回空字符串阻止非法调用）；
  - 监听 `resolvedEndpointId` 并同步触发 `controller.switchScope`，实现保存后自动失效旧草稿提案。
- **界面提示重构（收尾精准精简）**：
  - 移除原先的阻塞警告弹窗与重措辞；
  - 呈现轻量级提示横幅：
    ```vue
    <div v-if="!endpoint?.id || endpoint?.rowVersion === undefined" class="alert-banner info draft-hint">
      <Sparkles :size="16" />
      <div class="alert-content">
        <div class="alert-title">无需先保存，可直接生成 SQL</div>
        <div class="alert-desc">
          生成后可预览并应用到当前草稿，确认无误后再保存。
        </div>
      </div>
    </div>
    ```

### 4. 测试与验证 (`sqlAgent.test.ts` & `SqlAgentDrawer.behavior.test.ts`)
- **`sqlAgent.test.ts` 第 12 组完整回归测试套件（含 UUID 回退测试）**：
  - `generateDraftUuid` 标准 randomUUID、`getRandomValues` RFC 4122 v4 回退及缺失报错 3 重分支测试；
  - `isDraftEndpointId`、`parseDraftId`、`buildSqlAgentTaskBasePath` 路由构造验证；
  - `create`、`get`、`cancel`、`validate` 四个接口在 `draft:UUID` 下精准路由到 `/api/apps/{appId}/sql-agent/drafts/{draftId}/tasks/...`；
  - `extractDraftSubset` 适配 `null`/`undefined` 并返回 `rowVersion=0` 与空 SQL；
  - `canGenerate` 在未保存草稿下放行，且在缺数据源/缺 CSRF/缺需求时正确拦截；
  - 无 SQL 但手选表场景下，payload 携带所选表名与空 SQL 成功发起任务；
  - 内存草稿被用户编辑后，提案立即过期且禁止应用；
  - 接口保存后（切至真实 ID），旧提案彻底清空且无法应用；
  - 提案成功应用至内存草稿，期间无任何接口保存网络请求；
  - 两个未保存新接口（Draft A 与 Draft B）在两个 controller 下状态与数据完全隔离。
- **`SqlAgentDrawer.behavior.test.ts` 组件级生命周期测试**：
  - 未保存接口生成符合 RFC 4122 标准格式的 `draft:UUID` 并在关闭重开抽屉后完全保持；
  - 接口保存为真实 ID 后，`resolvedEndpointId` 切换为真实 ID，并自动清空旧提案；
  - 切换到另一个新建接口表单对象时，生成独立新 RFC 4122 UUID 实现隔离。

---

## 3. 自动化验证汇总

### 1. SQL Agent 关联单元测试
执行命令：
```bash
npx vitest run \
  src/sqlAgent.test.ts \
  src/components/editor/SqlAgentDrawer.behavior.test.ts \
  src/sqlAgentConversation.test.ts \
  src/components/editor/SqlAgentChatPane.test.ts \
  src/json/sqlAgentJsonValidator.test.ts
```
**结果**：
- 5 个测试文件全部通过（5/5 passed）。
- 95 项单元与行为测试全部通过（95/95 passed），0 失败，0 告警。

### 2. TypeScript 类型检查
执行命令：
```bash
npx vue-tsc --noEmit
```
**结果**：
- 退出码 **0**，0 错误，类型定义完全契合。

### 3. 代码格式与空白检查
执行命令：
```bash
git diff --check frontend/src/api/sqlAgent.ts frontend/src/sqlAgent.ts frontend/src/components/editor/SqlAgentDrawer.vue frontend/src/sqlAgent.test.ts frontend/src/components/editor/SqlAgentDrawer.behavior.test.ts
```
**结果**：
- 退出码 **0**，无行尾空格，无多余空行。

---

## 4. 交付文件清单

| 文件路径 | 修改性质 | 职责说明 |
|---|---|---|
| `frontend/src/api/sqlAgent.ts` | 修改 | 添加 RFC 4122 标准 `generateDraftUuid` 与回退、路由辅助函数与路径映射，适配 `extractDraftSubset` 允许空 `endpoint` |
| `frontend/src/sqlAgent.ts` | 修改 | `canGenerate`、快照计算、任务发起与提案应用放行未保存草稿，维持严格校验与失效保护 |
| `frontend/src/components/editor/SqlAgentDrawer.vue` | 修改 | 维护稳定标准草稿 UUID、挂接 scope 同步、轻提示压缩为无保存门槛规范文案 |
| `frontend/src/sqlAgent.test.ts` | 修改 | 新增第 12 组未保存草稿专项回归测试（含 RFC 4122 fallback 与非法 crypto 拦截等 10 项测试用例） |
| `frontend/src/components/editor/SqlAgentDrawer.behavior.test.ts` | 修改 | 新增未保存草稿标准 UUID 生命周期、保存切换、表单隔离 3 项组件级行为测试 |
| `docs/设计/2026-10-15-SQL-Agent-新建未保存草稿支持-agy回执.md` | 修改 | 本次交付前端独立回执文档 |
