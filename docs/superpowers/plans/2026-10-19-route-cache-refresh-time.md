# Interface Cache Refresh Time Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax.

**Goal:** Show each published interface's actual Redis configuration refresh time, including the automatic refresh performed after publishing a new revision.

**Architecture:** The encrypted route payload already contains `loadedAt`, which is written whenever a route is refreshed or rebuilt. The backend will expose that timestamp in endpoint summaries by reading the active Redis route payload without changing hit/miss counters. The cache management page will use `cacheRefreshedAt` per row and derive the page summary from the newest visible interface timestamp; global rebuild time remains an internal status metric and is not rendered as an interface refresh time.

**Tech Stack:** Java 21, Jackson, Redis/Lettuce, JUnit 5, Vue 3, TypeScript, Vitest.

---

### Task 1: Expose the route payload refresh timestamp

**Files:**
- Modify: `server/src/main/java/com/lingye/server/cache/PublishedRouteCache.java`
- Modify: `server/src/main/java/com/lingye/server/contract/Platform.java`
- Test: `server/src/test/java/com/lingye/server/cache/PublishedRouteCacheTest.java`

- [x] Add a failing test proving `refreshTime(path)` reads the timestamp written by `refreshAfterCommit` and returns empty for a missing or invalidated route.
- [x] Run the focused cache test and confirm the new test fails because the API is absent.
- [x] Implement a quiet route timestamp lookup that reads and validates the encrypted payload's `loadedAt` without incrementing hit/miss counters; add `cacheRefreshedAt` to endpoint summaries and endpoint details for published routes.
- [x] Run the focused cache tests and confirm the timestamp test and existing cache tests pass.

### Task 2: Render per-interface refresh times in the cache page

**Files:**
- Modify: `frontend/src/types.ts`
- Modify: `frontend/src/views/CacheManagementView.vue`
- Test: `frontend/src/views/CacheManagementView.test.ts`

- [x] Add a failing UI assertion with two published rows whose `cacheRefreshedAt` values differ from the global `lastRebuildAt`.
- [x] Run the focused UI test and confirm it fails because the page currently renders `lastRebuildAt` for every row.
- [x] Add the optional summary field, render each row's `cacheRefreshedAt`, derive the top “最近刷新” from the newest published row, and reload endpoint rows after manual or full refresh actions.
- [x] Run the focused frontend tests and production build. The requested agy CLI attempts were stopped after they targeted unrelated call-log files; the minimal cache-page patch was then applied directly while preserving those concurrent changes.

### Task 3: Integrate and document

**Files:**
- Modify: `docs/项目现状.md`
- Modify: `docs/计划索引.md`
- Modify: `docs/改造/2026-10-18-已发布接口共享缓存验收.md`

- [x] Run backend cache tests, frontend cache tests, frontend build, and `git diff --check`.
- [x] Verify the running service returns `cacheRefreshedAt` for the v10 published interface and that the cache page uses that timestamp rather than `lastRebuildAt`.
- [x] Record the behavior and validation evidence in the current status and cache acceptance documents.
- [ ] Commit the implementation and documentation together after verification.

### Task 4: Show published and cached versions

- [x] Read the published revision number from the cached route payload and expose it as `cacheRevisionNumber` alongside `publishedRevisionNumber`.
- [x] Render both versions in each cache-management row and highlight mismatches.
- [x] Verify the current interface returns `publishedRevisionNumber=11` and `cacheRevisionNumber=11` after a manual refresh.
