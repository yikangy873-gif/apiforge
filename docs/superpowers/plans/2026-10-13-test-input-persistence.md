# 测试工作台请求值持久化实施计划

> 2026-10-15 状态核对：已实现并提交 145a6a7；正文保留当时实施过程。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

> **For agentic workers:** 按步骤先测试再实现；Codex 负责后端和联调，Antigravity 负责前端，不提交当前工作区改动。

**Goal:** 测试工作台输入保存后重新打开仍能恢复，并保持已测试修订与线上契约不变。

**Architecture:** 在管理接口详情和创建/更新请求增加独立 `testInput` 元数据，通过现有元库 runtime_json 保存。它不进入配置指纹、历史修订和 publishedContract。前端显式保存 payload/headers/query，加载时优先回填 testInput，旧数据回退 jsonExample。

**Tech Stack:** Java/Jackson、现有 PostgreSQL 元库、Vue/TypeScript、JUnit/Vitest。

## 根因和复现

- EditorView.vue 中临时 testBody 与 form.jsonExample 独立；保存未携带 testBody，fill() 仅从 jsonExample 回填。
- 测试 POST 的 payload 仅执行，不存进 lastTest；现有 jsonExample 属于契约示例，参与修订指纹。
- 隔离接口执行 `SELECT :staff_id AS staff_id`，输入 `{"staff_id":"demo-42"}`，测试成功后保存、刷新再打开得到 `{}`，已复现。

## 后端（Codex）

文件：`server/src/main/java/com/lingye/server/contract/Platform.java`，新增 `server/src/test/java/com/lingye/server/contract/TestInputPersistenceTest.java`。

- [x] 先编写失败测试：POST/PUT/GET 完整往返；只更新 testInput 保持 revisionId/testedRevisionId/线上契约；旧客户端省略字段保留；null 清除；错误结构 400；PG 重开仍保留。
- [x] 执行 `LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -q -f server/pom.xml -Dtest=TestInputPersistenceTest test`，确认当前缺少字段导致失败。
- [x] 增加对象结构 `testInput: {payload: object, headers: object, query: object} | null`。缺省子字段归一为 `{}`，非法值报 400、field 为对应 testInput 子路径。PUT 缺省保留旧值；显式 null 清除。通过 endpoint 节点读写持久化并在详情返回，不修改配置指纹/发布快照。
- [x] 复跑上述测试后执行完整后端测试。

## 前端（Antigravity）

文件：types.ts、api/client.ts（检查归一化）、新增独立 testInput.ts/testInput.test.ts、EditorView.vue。

- [x] 先测试：加载独立输入/旧数据回退/空对象清空、保存JSON数值类型不变、仅测试输入变更可保存且不丢失后续输入。
- [x] 类型声明 testInput；在用户“保存”和“保存并测试”时携带捕获的输入，测试POST本身继续只执行；从详情回填 body/headers/query，切换接口清空未保存状态，迟到保存响应不覆盖用户后续输入。
- [x] 输入是否未保存单独计算，不进入接口配置指纹和测试资格；离开页面时提示，保存成功显示已保存，刷新只GET不自动写入。
- [x] `npm test` / `npm run build` 通过后写前端回执。

## 联调

- [x] 隔离数据源使用常量 SELECT：输入 → 测试 → 保存 → 重新打开仍保留；只保存输入后测试修订和发布资格不变。
- [x] 不修改现有业务接口、不执行业务SQL、不向业务库写入；完成后关闭临时服务。
