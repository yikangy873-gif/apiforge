# 发布修订校验与发布回执 Implementation Plan

> 2026-10-15 状态核对：已实现并集成，d596251 及后续前端发布协调器修复已有验收。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

**Goal:** 发布严格对应用户已测试并确认的修订；发布成功回执不依赖详情刷新。

**Architecture:** 两个 HTTP 入口统一要求 expectedRevisionId，在 catalogOperation 的同一事务内比较当前草稿并执行原测试门禁与发布。成功返回 publishedContract、publishedAt 和调用地址。空 rollback 不再隐式发布。前端由 Gemini 按独立对接文档实现。

**Tech Stack:** Java 21、JUnit 5、Spring MVC、PostgreSQL。

- [x] 新增真实 HTTP 回归，覆盖缺字段、旧修订已被另一已测修订替换、成功回执、测试门禁；先确认失败。
- [x] 实现事务内修订校验，更新 Main/Boot 入口，封堵空 rollback 兼容发布入口。
- [x] 更新旧 HTTP 测试调用方并运行后端全量回归；验证 PostgreSQL 多实例旧修订拒绝。
- [x] 编写 Gemini 对接文档：字段、状态、失败处理、联调验收及上线顺序；不修改前端代码。

验证：后端全集 90 项通过；随后新增 PostgreSQL 双实例用例并复跑 PublishRevisionGuardTest 3 项通过，当前报告合计 91 项，失败/错误/跳过均为 0。前端未修改，现有服务未重启。
