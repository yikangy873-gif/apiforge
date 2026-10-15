# Stability hardening implementation plan

> 2026-10-15 状态核对：已实现、验收并提交 70e9b96。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

> **For agentic workers:** Use test-driven-development and dispatching-parallel-agents for the disjoint modules below. Root owns Platform integration and metadata access. Do not commit; preserve the current uncommitted feature baseline.

**Goal:** Fix request blocking, metadata lock coupling, incomplete execution time budgets, and unreliable call-log persistence without changing authentication or existing publishing semantics.

**Architecture:** Retain both current HTTP entry points and give them bounded admission controls. Separate read-only metadata snapshots from serialized configuration mutations, and move external connection probes out of metadata transactions. Apply a monotonic execution deadline across connection acquisition and SQL execution. Move call records into a dedicated durable append-only store with bounded retention and observable failures.

**Tech stack:** Java 21, JDK HttpServer, Spring Boot, PostgreSQL/JDBC, Vue/TypeScript, JUnit, Vitest.

## Baseline and ownership

- Worktree: `/Users/yangyikang/.codex/worktrees/stability-hardening/lingye`.
- Baseline snapshot: `/tmp/lingye-stability-baseline-qgm2b4yo` (includes latest working source, not only HEAD).
- Prior baseline verification: frontend 347 tests; backend 191 tests (PG16; `LC_ALL=C LANG=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin`).
- No agent may edit `Platform.java` except root. Shared integration changes must be reported to root.
- Use fresh temporary PostgreSQL clusters and ephemeral HTTP ports. Do not restart or mutate the user's running service or databases during development.

## Task 1: Bounded concurrent HTTP handling

**Files:** `ContractServer.java`, `Main.java`, new shared admission helper and Boot filter, new HTTP concurrency tests.

- [x] Add failing tests that hold a published request on a latch, then require `/api/apps` to return before release; saturate invocation capacity and require a prompt 429 without executing SQL; verify permits return on errors.
- [x] Give management, test execution, published invocation and metadata operations separate bounded capacities. Do not create an unbounded request queue or use a caller-runs policy that blocks the dispatcher.
- [x] Keep request IDs, custom published paths, error envelopes, and existing APIs compatible. Apply admission controls to the Boot entry point too.
- [x] Close owned workers and resources on shutdown; allow a bounded drain period.
- [x] Run new tests plus existing custom-route HTTP, GET transport and metadata HTTP tests.

## Task 2: Metadata lock scope and direct invocation snapshots

**Files:** `CatalogRepository.java`, `PostgresCatalogRepository.java`, `Platform.java`, new metadata isolation tests.

- [x] Add failing tests proving a blocked connection probe does not block another reader or formal invocation; preserve rejection of stale proofs.
- [x] Add a read-only repository boundary that does not take the global write advisory lock. Read one transactionally consistent snapshot.
- [x] Fetch only the selected published route, endpoint snapshot and required datasource/app for formal invocation, preserving route conflict, offline and custom-path behavior.
- [x] Keep configuration validation and writes serialized and atomic; preserve optimistic locks and cross-process route uniqueness.
- [x] Apply bounded metadata connection/lock/statement waits. Use pooled metadata connections and close them at Platform shutdown.
- [x] Run repository concurrency, proof isolation, publish guards, route and restart tests.

## Task 3: End-to-end execution and client wait budgets

**Files:** SQL execution/session classes, workflow execution as needed, `frontend/src/api/client.ts`, timeout regression tests. Platform wiring belongs to root.

- [x] Add a failing real-Postgres test: three `SELECT pg_sleep(0.65)` statements with a 1-second budget must time out and roll back rather than succeed after roughly 2 seconds.
- [x] Use one monotonic deadline; pass only remaining time to statements and check it before response materialization/commit. Include business connection acquisition via an integration hook supplied to root.
- [x] Bound JDBC network/lock waits so cancellation and commit do not wait forever. Preserve unknown-result semantics after unconfirmed writes/commit and never retry SQL.
- [x] Add request timeouts covering both response headers and response bodies in the frontend. Execution timeout must account for configured endpoint duration, not prematurely use a fixed short limit. A client timeout means unconfirmed outcome, not proven rollback.
- [x] Run targeted SQL/workflow tests, frontend client tests, full frontend tests and build.

## Task 4: Durable call log store

**Files:** New dedicated call-log store and tests. Root wires `Platform.java` and API metadata.

- [x] Add failing tests for append/reopen, concurrent append, retention, migration from `open-calls.json`, partial final line recovery, write failure visibility and successful append recovery.
- [x] Append and force complete records to disk rather than rewrite the entire history per request. Bound retained record count and age; compact atomically at bounded intervals.
- [x] Serialize writers sharing a directory, including multiple JVMs; recover only complete records. Preserve legacy records and IDs during migration.
- [x] Expose degraded persistence state without changing an already committed business result into a failure; log warnings without request payloads or credentials. Keep failed writes visible as unpersisted, never silently claim durability.
- [x] Store requestId with every call record; keep redaction, existing filtering/pagination and trial-vs-published separation.
- [x] Run store tests and independent-call-log regression suite.

## Task 5: Integration, review and acceptance

- [x] Integrate helpers into Platform and resolve source ownership boundaries.
- [x] Have an independent agent review requirements and then correctness/resource lifecycle. Fix actionable findings.
- [x] Run full backend tests with isolated PG16 clusters and full frontend tests/build.
- [x] Verify real HTTP concurrency/overload, total timeout/rollback, metadata probe isolation, call-log restart/migration/write failure and requestId retention.
- [x] Integrate only task changes into the user's checkout with baseline conflict checks; preserve concurrent edits.
- [x] Write an acceptance report with commands, counts and remaining limitations. Verify temporary servers and database processes exited; no screen automation is needed.
