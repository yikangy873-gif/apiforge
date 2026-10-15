# 接口可读版本号 Implementation Plan

> 2026-10-15 状态核对：已实现，A01–A15 验收及本机页面生效已有证据。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [x]`) syntax for tracking. 用户指定 Grok CLI 后端、Antigravity CLI 前端并行；按本文边界实施，不提交 Git，由 Codex 独立验收。

**Goal:** 将接口修订的用户可见短 UUID 改成服务端持久化的 `v1`、`v2`，草稿、测试、线上、历史、文档及相关提示保持一致。

**Architecture:** 每个接口独立编号；UUID 继续作为内部不可变身份和发布/回退/并发校验依据，新增正整数编号只用于展示。编号不进入配置指纹；服务端在现有目录事务内分配和持久化，前端只能格式化或按 UUID 查询服务端已返回的编号，禁止用 rowVersion、数组位置或 UUID 自行编号。

**Tech Stack:** Java 21 / Jackson / JUnit / PostgreSQL 目录存储，Vue 3 / TypeScript / Vitest，隔离 HTTP、PG 和 Playwright 验收。

## 冻结规则与契约

1. 新接口的第一个已保存草稿为 v1。现有 configStamp 判断产生新 revisionId 时才递增。无改动保存、只保存 testInput、重复测试、发布、下线、读取，不分配新编号。编号由服务端决定，忽略客户端伪造的编号。
2. 测试对应被测的已保存版本；线上对应发布的不可变快照。发布草稿 v2 后线上就是 v2，不另造发布流水号。测试中草稿被改成 v3，也不能把 v2 的测试标成 v3。
3. 回退是复制旧配置为全新的未测试草稿：v3 回退到 v1 的配置产生 v4；线上版本和旧快照保持原样。历史超过 50 条被裁剪后仍继续递增，不复用编号。
4. 旧数据按现存历史数组从旧到新的次序为不同 UUID 补号；缺失的线上/测试 UUID 在当前草稿之前补号；相同 UUID 只能对应一个编号。已有合法编号优先保留，分配跳过已占用编号。当前草稿的新分配编号高于已知最大值。旧历史已经裁剪时不宣称恢复不可知的原始序号。
5. 老目录读入补号须确定、刷新/文件重启/PG 两实例读取稳定；后续写入持久化补齐字段。不得改变旧业务配置、configStamp、revisionId、测试证明或发布快照内容。目录仓库的事务锁继续保证并发保存不会撞号。保留现有扩展字段和旧构造方式的兼容。
6. 对外契约（新增字段可选以便前端兼容老响应）：

```ts
// Endpoint 详情和列表（列表至少含 revisionNumber）
revisionId: string
revisionNumber: number                  // 正安全整数
testedRevisionId: string | null
testedRevisionNumber: number | null
publishedRevisionId: string | null
publishedRevisionNumber: number | null
// PublishedContract、RevisionSummary、持久化 PublishedSnapshot
revisionId: string
revisionNumber: number
// 测试结果：revisionNumber 对应 result.revisionId；testedRevisionNumber 对应 testedRevisionId
// 发布回执：revisionNumber、publishedRevisionNumber，publishedContract.revisionNumber
// 回退回执：新草稿 revisionNumber，可增加 rolledBackFromRevisionNumber
```

7. 展示优先为 `v${revisionNumber}`，无版本为“尚未保存 / 尚未测试 / 未发布”等对应状态。旧响应有 UUID 没有编号则显示“版本号待同步”，不得把短 UUID 继续当版本号，也不得猜成 v1。必要时完整 UUID 仅放 title/诊断详情，业务交互继续传 UUID。
8. 展示覆盖：发布版本管理三栏、正式调用目标说明/结果、历史版本表格、接口文档版本徽标、发布成功/冲突/未确认/状态刷新等版本提示。未保存编辑沿用最近保存的版本并明确未保存，不预支下一个编号。异步调用捕获当时 UUID 和编号，不能在返回后用最新线上编号覆盖。

## Task 1: Grok 后端（只编辑 server/ 和后端回执）

**Files:**
- Modify: `server/src/main/java/com/lingye/server/contract/Platform.java`
- Create: `server/src/test/java/com/lingye/server/contract/RevisionNumberTest.java`
- Modify as needed: server/ 内现有 HTTP/PG 测试和目录持久化辅助代码
- Receipt: `docs/改造/2026-10-14-可读版本号-Grok后端回执.md`

- [x] 先添加失败测试并执行，记录失败证据。基本断言如下（使用现有 PublishRevisionGuardTest 的隔离建源/建应用 fixture）：

```java
assertEquals(1L, ((Number) created.get("revisionNumber")).longValue());
assertEquals(created.get("revisionNumber"), unchanged.get("revisionNumber"));
assertEquals(2L, ((Number) changed.get("revisionNumber")).longValue());
assertEquals(changed.get("revisionNumber"), tested.get("revisionNumber"));
assertEquals(changed.get("revisionNumber"), receipt.get("publishedRevisionNumber"));
assertEquals(3L, ((Number) rolledBack.get("revisionNumber")).longValue());
```

- [x] 最小实现：目录读写及 snapshotOf/copyPublished/复制测试对象保留编号；配置改动和回退分配；详情、列表、历史、测试/发布回执返回；补号和计数不参与 configStamp。保持原有发布门禁和乐观锁语义。
- [x] 测试真实文件重开；旧目录删除编号后重开映射稳定；同 UUID 在草稿/测试/发布/历史编号一致；保存一次后再次重开仍一致；构造历史裁剪和客户端伪造编号案例。
- [x] 添加隔离 PostgreSQL HTTP 测试，两个 Platform 实例交替更新，旧 rowVersion 返回 409，无重复编号；回退和发布快照通过真实 HTTP 检查。不得连接现有业务数据库。
- [x] 执行并在回执列明通过/失败/跳过：

```sh
LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -q -f server/pom.xml -Dtest=RevisionNumberTest test
LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -q -f server/pom.xml test
```

## Task 2: Antigravity 前端（只编辑 frontend/ 和前端回执）

**Files:**
- Modify: `frontend/src/types.ts`, `frontend/src/api/client.ts`, `frontend/src/publishedContract.ts`, `frontend/src/publishedState.ts`, `frontend/src/views/EditorView.vue`
- Create: `frontend/src/revisionNumber.ts`, `frontend/src/revisionNumber.test.ts`
- Modify as needed: `frontend/src/publishedState.test.ts`, `frontend/src/api/client.test.ts`, 其他直接相关的 frontend/ 文件
- Receipt: `docs/设计/2026-10-14-可读版本号-Antigravity前端回执.md`

- [x] 先写失败测试并执行。集中格式化函数推荐如下，字段解析只接受正安全整数，不强转字符串、不接收 NaN/小数/负数：

```ts
export function validRevisionNumber(value: unknown): number | null {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0 ? value : null
}
export function revisionVersion(value: unknown, revisionId?: string | null, empty = '—'): string {
  const n = validRevisionNumber(value)
  return n !== null ? `v${n}` : revisionId?.trim() ? '版本号待同步' : empty
}
```

- [x] 类型/解析/发布回执合并/异步调用快照贯通编号。不得影响 configOf、配置指纹、revisionId 比较、expectedRevisionId 或回退请求。没有编号的旧响应诚实显示待同步，不用 rowVersion 猜。
- [x] 改所有上述版本展示点；历史表使用服务端编号，未保存状态保留；调用结果捕获旧编号，重拉状态不能把历史结果错标新版本；失败/冲突/未确认提示保持语义正确。
- [x] 增加有差异编号的三状态样本（草稿 v3、测试 v2、线上 v1）；发布回执及老响应兼容、测试解析和捕获调用版本的测试。
- [x] 执行并在回执列明通过/失败/跳过：

```sh
npm --prefix frontend test
npm --prefix frontend run build
```

## Task 3: Codex 独立验收与本机生效

- [x] A01 新建 v1；A02 实质配置保存递增；A03 重复保存/testInput 保存不递增。
- [x] A04 测试版本绑定 UUID；A05 发布版本与发布快照编号一致，旧 expectedRevisionId 仍拦截。
- [x] A06 回退生成新编号且未测试；A07 历史裁剪后继续递增。
- [x] A08 文件重开稳定；A09 旧数据补号一致、已编号不变；A10 PostgreSQL 两实例/409 验证。
- [x] A11 草稿/测试/线上三个版本差异显示正确；A12 历史/文档/提示一致且不再用短 UUID 作版本。
- [x] A13 老响应无编号和无版本状态诚实显示；A14 正式调用异步捕获编号，保存/发布/回退继续用 UUID。
- [x] A15 独立跑前后端全量测试和构建，浏览器在隔离环境进行保存/刷新/版本历史核验；严禁对现有业务接口执行测试或正式调用。
- [x] 写入 `docs/改造/2026-10-14-可读版本号验收.md`，实际证据和未通过项明确区分，不把跳过视为通过。
- [x] 全部通过后构建新后端，快照核对现有配置，使用原 LaunchAgent 更新本机后端，读取实际页面检查版本号已显示；不得发布/修改业务接口配置。屏幕控制按需启用，验收浏览器在 finally 关闭并检查残留。

## 协作约束

- 两 CLI 共用当前干净工作区和 `codex/readable-revision-versions` 分支，分别限定 server/、frontend/，不要覆盖对方改动、改冻结契约、切分支、提交 Git、重启现有服务或操作真实业务数据。
- 遇到契约冲突写在回执交给 Codex，不能仅凭进程退出或自报完成判定验收通过。完成时打印 `READABLE_REVISION_BACKEND_DONE` 或 `READABLE_REVISION_FRONTEND_DONE` 并列改动、测试、遗留项。
