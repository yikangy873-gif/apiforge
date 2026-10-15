# 仅发布生成版本快照 Implementation Plan

> 2026-10-15 状态核对：已实现并更新本机；正文末尾“尚未部署”是当轮状态，后续部署证据见计划索引。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

> **For agentic workers:** 按本计划逐项执行；用户明确指定 Grok 后端、Antigravity 前端。Codex 负责契约、协调和验收。已授权实施，不再询问是否开始；不提交 Git。

**Goal:** 从本次变更起，接口只有发布成功才新增不可变历史快照；保存/测试/回退只维护一份当前草稿，实际减少 PostgreSQL 和文件存储增长。

**Architecture:** 分离可变草稿与不可变发布快照。Platform 停止在普通保存和回退时归档草稿；PG 使用每接口一份可更新草稿存储，不能继续给每次草稿保存插入 ly_endpoint_revision。发布快照和线上路由仍独立、事务一致。已有历史原样兼容，不删除旧数据。

**Tech Stack:** Java 21、PostgreSQL/Flyway、文件 JSON、Vue 3、TypeScript、JUnit、Vitest。

## 冻结契约

1. 创建/修改/保存/测试草稿，不新增历史快照；后端重启及多实例读取仍保留最新草稿和其测试状态。不得通过只过滤版本列表掩盖数据库仍增量的问题。
2. 只有发布成功才归档当前配置；发布校验失败、路由冲突、事务回滚不能残留新快照或切换线上。同 revisionId 的重复发布不能重复存快照。
3. 继续使用现有 revisionId、rowVersion、expectedRevisionId 和测试一致性门禁。revisionId 在配置变化后仍更新，revisionNumber 沿用现有修订计数，不在本轮重编号历史，也不改变旧 API 字段含义。因此发布历史版本号可能有间隔，前端不得自行补号或按列表下标编号。
4. listRevisions 继续返回历史快照及最多一条当前草稿，currentDraft:true 只代表当前工作副本，不是新增历史快照。已发布与当前草稿共用同一 revisionId 时仍按既有去重规则。API 字段保持兼容。
5. 回退将已有快照复制到当前草稿（新修订标识、未测试），不归档被覆盖的未发布草稿，不改线上快照。新产生的未发布且已被替换的草稿不可回退；既有旧历史仍可回退。不得允许以任意当前草稿 revisionId 制造“历史回退”。
6. 快照继续完整冻结 SQL、参数、路径模式/完整路径、成功 HTTP 状态、响应配置、执行限制、工作流和数据源等现有信息；编辑草稿或数据源不改变线上行为。
7. 老数据保留：文件历史及 PG 历史/发布记录不删除、不重编号。新增 Flyway V5（先确认未被占用）兼容现有 V1–V4 数据；旧草稿指针/旧目录迁移读取正确。不要修改已部署迁移文件。
8. 真正减少存储：新建接口连续保存 N 次后，ly_endpoint_revision 的数量仍为 0；首次发布后为 1；再连续保存/测试/回退不增长；下一次不同修订发布才增长。保留必要测试审计记录，但不能为保存审计额外生成配置快照；不要把每个完整 Endpoint（含整个 revisionHistory）递归写进新快照。历史兼容写入不得重复新增旧数据。
9. 前端文案：“仅发布成功时生成版本快照；保存只更新当前草稿”。保留当前草稿状态，明确它不是历史快照；回退提示：“将覆盖当前草稿，需重新测试后发布；线上版本不变”。保留既有未保存保护，不增加新的多重确认流程。
10. 旧数据兼容说明可用简短辅助文案：“已有历史记录保留”。不谎称所有旧快照均曾发布，不改变旧接口为只显示发布记录而丢失已承诺保留的可回退历史。

## 任务 1：Grok 后端

**Files:** server/src/main/java/com/lingye/server/contract/Platform.java、server/src/main/java/com/lingye/server/store/PostgresCatalogRepository.java、新增必要 Flyway 迁移与 server/src/test 测试。只修改后端及自己的回执。

- [x] 先写并运行失败测试：连续保存不增加历史；PG 表计数不增长；发布成功新增、重复发布不重复；发布失败无快照。
- [x] 去掉 updateEndpointLocal/rollbackLocal 对当前草稿 rememberRevision；历史查找仅允许保留历史/已发布快照，不凭当前草稿生成可回退快照。
- [x] 实现单份可变 PG 草稿，与 immutable revision 脱钩；兼容迁移及测试审计的外键关系。不能仅去掉 Java 历史归档而保留 saveRevision(id,ep,sources) 每次追加。
- [x] 保留旧历史和线上配置；测试涵盖文件重启、PG 重启/多实例、并发 rowVersion 冲突、旧测试证明失效、脚本/工作流、下线后历史、回退后再发布。原本依赖“保存自动归档”的测试应改为先发布或独立构造旧格式 fixture，不能删掉兼容性覆盖。
- [x] 将 server/pom.xml 和 src 复制到自己 /tmp/server-build，执行 LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -q -f <临时目录>/pom.xml clean test。server/target 可能被编辑器 JDT 改写，不要部署它。
- [x] 回执 docs/改造/2026-10-14-仅发布快照-Grok后端回执.md：列出设计、迁移、改动、真实测试结果、表数量证据及兼容边界。

## 任务 2：Antigravity 前端

**Files:** frontend/src/views/EditorView.vue；如需修改版本状态 helper、类型或测试，仅限前端。不得编辑 server/、ParameterPanel.vue、脚本或旧文档。

- [x] 按冻结契约更新版本历史描述和回退提示，查找其他“保存生成快照”相关文案并修正。
- [x] 区分当前草稿和不可变快照，不把草稿渲染成历史；保留后端版本号、published/currentDraft、线上标识、请求定义和回退入口。
- [x] 保留旧历史的可回退能力。回退后刷新 detail/revisions，正确展示未测试及线上未变；保存后刷新列表不能本地追加旧草稿充当历史。
- [x] 行为逻辑变化先补失败测试；纯文字改动不写只镜像字符串的脆弱测试。运行 npm --prefix frontend test 和 npm --prefix frontend run build。
- [x] 回执 docs/设计/2026-10-14-仅发布快照-Antigravity前端回执.md：改动、命令与实际结果；不能把自测称为 Codex 验收。

## 任务 3：Codex 验收

- [x] 复核两侧实际 diff，独立冻结后端源码运行相关及全量测试，前端测试/构建。
- [x] 隔离 PG 验证 create/save/test/publish/edit/rollback/republish 的修订表计数；只验证临时数据，不能触发真实 /staff 写入。
- [x] 检查旧格式迁移保留历史、线上调用冻结、不覆盖前几轮改动；记录尚未部署的事实。
- [x] 写 docs/改造/2026-10-14-仅发布快照验收.md；必要屏幕验收按需开启，结束关闭本次屏幕服务/测试浏览器并核对身份，不关闭用户浏览器或 Codex。

## 共同边界

- 当前工作区已有大量前轮改动，增量编辑；禁止 reset、checkout 恢复、stash、覆盖、提交或 push。
- 实现人员不重启现有服务、不连接或迁移真实数据库、不改真实接口；所有迁移和业务调用使用隔离测试数据库。
- 使用正常 CLI 既有权限，不修改全局权限/凭证。不输出环境文件、口令或真实业务参数。
- 后端修订号语义和 API 若需变更，先记录给 Codex，不自行改变前端契约。


## Codex 验收补充

独立验收已完成，详情见 `docs/改造/2026-10-14-仅发布快照验收.md`。验收修复了历史满50条失败发布恢复、旧物理来源/快照去重、旧格式有效响应配置兼容和回退刷新跨路由覆盖。数据源变化影响已归档当前修订时，创建新草稿修订并要求重新测试，已有快照编号/身份保持不变。最终后端149、前端300项测试通过，双HTTP+隔离PG及浏览器验证通过。现有运行后端和元库未部署/迁移。
