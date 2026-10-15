# SQL Table Context Implementation Plan

> 2026-10-15 状态核对：已实现并验收，后续表查询减负和选表弹窗继续升级。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

> **For agentic workers:** Use the backend metadata, SQL analysis and frontend component tasks below in parallel; integrate and review before delivery. Do not commit existing or new work without the user's request.

**Goal:** Add manual table selection, SQL table identification and real PostgreSQL schema expansion inside the SQL configuration area, with bounded metadata load and no changes to business SQL execution.

**Architecture:** Read source credentials in a short catalog snapshot operation, then query metadata through separate bounded connections outside the platform lock. Keep SQL analysis static and separate from execution validation. Save manual table identifiers as editor metadata; never include them in runtime fingerprints or published contracts.

**Tech Stack:** Java 21, PostgreSQL JDBC, JSqlParser 5.3, legacy HttpServer plus Spring Boot adapters, Vue 3, TypeScript, JUnit and Vitest.

## Shared API contract

- `GET /api/datasources/{id}/tables?schema=&search=&limit=50&offset=0&refresh=false`: `{tables:[{schema,name,comment,kind}],hasMore}`.
- `GET /api/datasources/{id}/table-structure?schema=&name=&refresh=false`: `{schema,name,comment,columns:[{name,type,nullable,defaultValue,comment,primaryKey,unique}],foreignKeys:[{name,columns,referencedSchema,referencedTable,referencedColumns}],fetchedAt}`.
- `POST /api/sql/tables` with `{sql}`: `{tables:[{schema,name,aliases,roles}],status,message}`; unqualified schema is empty and is resolved by the structure endpoint using the configured connection search path.
- Endpoint create/update/get accepts `selectedTables:[{schema,name}]` as editor-only metadata. Omitted selections are preserved for the same data source; changing a source clears them unless explicitly replaced. Reject invalid identifiers or excessive selections, deduplicate exact identifiers.

## Tasks

- [x] Backend: test PostgreSQL catalog discovery, comments, complete column types, keys, privileges, refresh/TTL, timeouts, concurrent saturation and connection configuration changes. Implement prepared read-only catalog queries with independent connections, fail-fast global/per-source gates, bounded TTL cache and bounded statement/socket/connect timeouts.
- [x] Static analysis: test nested subqueries (including `pb_base_data`), CTE scopes, quoted identifiers, duplicate aliases and read/write table roles; verify partial SQL fails safely. Implement `SqlTableReferences.analyze` with bounded input/parser execution and no database execution.
- [x] Frontend: test table-source merging, request cancellation/stale guards and API shapes. Add compact `TableContextPanel` with manual searchable paginated picker, real lazy structure loading, source labels, errors and refresh. Debounce SQL analysis and bound concurrent structure requests.
- [x] Persistence: test selections survive reopen and data source changes but do not create executable revision changes or alter publication/test eligibility. Preserve them in endpoint metadata and exclude from PostgreSQL runtime projections.
- [x] Integrate inside the SQL editor container with an accessible toolbar toggle; leave request/response/test panel routing intact. Restore selections through `configOf`, include in dirty identity but exclude execution identity.
- [x] Wire both legacy ContractServer and Boot routes. Verify red/green targeted tests, all frontend tests/build and backend tests, then use current running UI for visual acceptance. Verify real metadata against the configured source without running the user's SQL or saving changes to their endpoint.
- [x] Review changes, address actionable issues, close task-created browser tabs/screen-control service and report test evidence and limits.

## Verification commands

`export JAVA_HOME=$(/usr/libexec/java_home -v 21); export LANG=C LC_ALL=C; source scripts/runtime.sh; lingye_maven; lingye_pg_bin; export LINGYE_PG_BIN="$PG_BIN"; "$MVN" -f server/pom.xml test`

`npm --prefix frontend test`

`npm --prefix frontend run build`

Existing uncommitted work is a baseline, not part of this feature; preserve it in place.
