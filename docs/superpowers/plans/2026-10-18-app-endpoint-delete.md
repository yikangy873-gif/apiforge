# 应用与接口删除入口补齐

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. 前端源码与前端测试由实际 agy CLI 在明确工作目录执行。

**Goal:** 用户能在应用列表、应用详情和接口列表明确找到删除功能，确认后调用现有 DELETE API。

**Architecture:** 复用现有应用删除 SQL 资产和接口单独删除能力，应用删除前必须先清空接口，不改变 DELETE 成功的 204 返回；有接口时管理 API 返回 409。前端确认对话框冻结删除目标、阻止重复提交、展示错误；路由切换后迟到响应不得改变当前页面。历史调用日志、共享数据源及业务表保留。

**Tech Stack:** Vue 3 / TypeScript / Vitest；Java 21 / Spring Boot 及 JDK HTTP；隔离 PostgreSQL 16。

## 批次一：入口与交互

- [ ] 实际 agy 先写测试并确认红灯：接口列表删除入口/取消/成功刷新/失败保留目标，应用详情删除返回首页，应用列表错误可见，删除中不能重复提交或切换目标。
- [x] 修改 `frontend/src/views/AppsView.vue`、`AppApisView.vue` 和必要的 `EditorView.vue`；应用有接口时禁用删除并提示先清空，空应用沿用现有 DELETE API，已发布接口停止新调用及日志保留。
- [ ] 路由切换、卸载与迟到加载/删除响应使用目标和请求代次校验；错误留在对话框内，删除成功后才移除列表条目/跳转。
- [ ] 独立运行 `cd frontend && npm test` 与 `npm run build`，根代理审查差异。

## 批次二：持久化与验收

- [ ] 检查 `Platform`、`PostgresCatalogRepository`、两个 HTTP 入口的现有删除语义；补充 `server/src/test/java/com/lingye/server/store/AppEndpointDeletionPostgresTest.java`，只使用 `IsolatedPostgres` 创建的专用测试库。
- [ ] 验证接口删除后路由和历史修订不可再访问；应用删除级联配置；其他应用/数据源/业务表和历史调用日志保留；跨应用错误目标不能删除；重新连接目录后仍正确。
- [ ] 如发现持久化错误，先用失败测试定位后最小修复；无需为入口功能改动返回格式或重构持久化架构。
- [ ] 运行聚焦 Maven 用例和必要的回归；核对测试临时 PostgreSQL/JVM 已退出，不修改现有 7 个应用和 2 个接口。
- [ ] 维护项目现状、计划索引及验收记录；确认主目录无其他改动后合入本机 main，不推送远端。
