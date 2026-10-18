# 已发布接口共享缓存 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 为 PostgreSQL 元库模式下的已发布接口增加 Redis 兼容的共享路由快照缓存，在发布提交后预热、下线和删除提交后失效，并用单飞/分布式租约避免并发回源；正式调用以 Redis 为唯一运行配置源，并提供一键原子重建全部已发布缓存。

**Architecture:** 缓存的粒度是规范化完整请求路径的“路由桶”，值是现有 `readInvocation()` 返回的完整调用根对象，因此同一路径下的多 HTTP 方法和错误方法保持原有解析行为。每个进程用 `CompletableFuture` 做单飞，Redis 用短租约协调多进程回源；发布事务只记录变更，提交成功后再删除并重新加载路由桶。正式调用只读 Redis，缓存 miss、Redis 故障或载荷损坏返回明确的路由缓存不可用错误，不在请求链路回读元库。管理操作和发布后的刷新才访问元库；全量刷新写入新 namespace，计数校验通过后原子切换 active namespace。缓存只保存已发布调用配置和必要的冻结数据源密文，不保存查询结果、草稿或明文口令。

**Tech Stack:** Java 21、现有 `Platform`/`CatalogRepository`、PostgreSQL、JDBC/HikariCP、Jackson、Lettuce Redis client、JUnit 5；继续使用现有 `SecretBox` 加密缓存载荷。

## 当前实施状态（2026-10-18）

第一阶段代码已落地：后端 Redis store、加密 route bucket、严格 Redis-only 调用、发布后刷新、下线/删除失效、进程内单飞、Redis 路由租约、失效 tombstone、active namespace 全量重建、管理 API 与独立缓存管理页均已实现。真实 Redis、跨进程共享、隔离 PostgreSQL 全链路和生产运行核对尚未执行：本机没有 Redis，且缺少 `/usr/lib/postgresql/16/bin/initdb`。压测、pipeline/连接池调优和生产 Redis 故障注入保留到第二阶段/上线前验收，不把本机 `disabled` 模式当作生产验证。

---

## 1. 设计边界与现状约束

旧平台的有效思路是“配置缓存而不是结果缓存、显式 reload、按 key 回源、并发等待”，但本次不要复制它的三个缺陷：普通 `set` 不能可靠实现 NX 锁、整表删除后逐项回填会暴露半成品、递归重试没有总次数。灵页按你的生产保障方式把 Redis 作为正式调用的硬依赖；Redis 故障时接口快速返回可识别错误，恢复后通过一键全量刷新恢复服务，不让请求线程长时间等待失败的元库回源。

当前 PostgreSQL 调用路径每次先执行 `Platform.invocationOperation()`，再由 `PostgresCatalogRepository.Transaction.readInvocation()` 查询 `ly_active_route`、发布修订和冻结数据源；业务 SQL 随后才连接业务库执行。缓存只减少这段元库读取、事务和连接压力，不改变业务库 SQL 执行次数。`Platform` 的发布、下线和删除都通过 `catalogOperation()` 提交，缓存变更必须挂在提交之后。

文件模式没有每次调用的元库查询，继续保留现有内存路径；共享缓存首先只在 `repository != null` 的 PostgreSQL 模式启用。开发机没有 Redis 时使用 `disabled` 模式和现有元库/文件路径做开发验证；生产必须显式启用 `redis`，不能把 disabled 模式当作生产运行方式。

## 2. 文件清单与职责

**新增：**

- `server/src/main/java/com/lingye/server/cache/PublishedRouteCache.java`：路由桶解析、单飞、租约等待、提交后刷新/失效、全量 namespace 重建和统计。
- `server/src/main/java/com/lingye/server/cache/PublishedRouteCacheStore.java`：共享缓存后端接口，定义 `get`、`put`、`delete`、`tryAcquire`、`release`、active namespace 读取/切换。
- `server/src/main/java/com/lingye/server/cache/InMemoryPublishedRouteCacheStore.java`：单元测试和本地无 Redis 验收使用的有界测试后端；不作为生产共享后端。
- `server/src/main/java/com/lingye/server/cache/RedisPublishedRouteCacheStore.java`：Lettuce Redis 实现，所有命令使用短连接超时和 TTL。
- `server/src/main/java/com/lingye/server/cache/PublishedRouteCacheConfig.java`：环境变量解析、默认值和参数校验。
- `server/src/main/java/com/lingye/server/cache/RouteCacheMutationJournal.java`：事务内记录需要刷新或失效的规范化路径，去重并保留旧、新路径。
- `server/src/test/java/com/lingye/server/cache/PublishedRouteCacheTest.java`：缓存协议、单飞、租约、旁路、解码失败和有界重试测试。
- `server/src/test/java/com/lingye/server/cache/RedisPublishedRouteCacheStoreTest.java`：使用可注入的 Redis 命令假件覆盖 NX/EX、compare-and-delete 和 TTL 参数，不依赖开发机 Redis。
- `server/src/test/java/com/lingye/server/contract/PublishedRouteSharedCachePostgresTest.java`：隔离 PostgreSQL 下验证调用、发布、下线、删除和跨 `Platform` 共享缓存。
- `frontend/src/api/client.ts`：增加按应用/接口手工刷新已发布路由缓存的管理 API。
- `frontend/src/views/EditorView.vue`：在已发布接口的操作区增加“刷新缓存”按钮和结果提示；不改变草稿、测试或发布状态。
- `frontend/src/api/client.test.ts`、`frontend/src/views/EditorView.cache.test.ts`、`frontend/src/views/AppApisView.cache.test.ts`：覆盖请求路径、按钮可见性、忙状态、全量刷新计数和严格失败提示。
- `docs/设计/2026-10-18-已发布接口共享缓存合同.md`：运行语义、严格 Redis 依赖、全量重建、配置与安全合同。
- `docs/改造/2026-10-18-已发布接口共享缓存验收.md`：实际测试、运行产物、全量重建计数和已知限制。

**修改：**

- `server/pom.xml`：增加由 Spring Boot BOM 管理版本的 `io.lettuce:lettuce-core`。
- `server/src/main/java/com/lingye/server/contract/Platform.java`：持有共享缓存、调用前读缓存、提交后应用 mutation journal，并为应用 code 变更记录旧/新路由。
- `server/src/main/java/com/lingye/server/contract/ContractServer.java`：增加 `POST /api/apps/{appId}/endpoints/{endpointId}/cache/refresh` 管理入口。
- `server/src/main/java/com/lingye/server/contract/EndpointRoutePolicy.java`：集中暴露缓存使用的规范化路径函数，确保缓存 key 与 `readInvocation()`/`resolveCall()` 完全一致。
- `server/src/main/java/com/lingye/server/store/PostgresCatalogRepository.java`：只抽取一个可复用的 `readInvocationRoot(method,path)` 读取入口；SQL 和结果字段不改变。
- `server/src/main/java/com/lingye/server/store/PostgresCatalogRepository.java`：增加一次读事务扫描全部 `ly_active_route` 并按 request path 组装路由桶，供全量刷新使用。
- `docs/计划索引.md`：登记本计划为待实施项；实现完成后补验收链接。
- `docs/项目现状.md`：实现完成后补缓存开关、当前运行模式、验证范围和多实例限制。

## 3. 缓存合同

缓存 key 使用 `activeNamespace + sha256(normalizedPath)`，不把原始路径直接拼到 Redis key，避免特殊字符和超长 key；默认 namespace prefix 为 `lingye:published-route:v1:`，另有 `prefix:active` 指向当前 namespace。值是加密后的 JSON envelope：

```json
{
  "schema": 1,
  "requestPath": "/api/open/demo/orders",
  "loadedAt": "2026-10-18T12:00:00Z",
  "root": { "schemaVersion": 2, "apps": [], "endpoints": [], "sources": [] }
}
```

`root` 与当前 `readInvocation()` 返回形状一致，允许 `endpoints` 包含已发布接口，也允许包含未发布草稿以保留“接口还没发布”的现有错误。缓存命中后必须 `deepCopy()` 再交给新的请求 `Platform`，禁止多个请求共享可变 Jackson 节点。正式配置默认不设置 TTL，发布/下线/删除失效和 namespace 清理是正确性机制；如果运维明确设置 TTL，必须保证过期前完成全量刷新，否则 miss 会按严格模式返回不可用。

缓存只存配置快照；不缓存业务 SQL 结果、不缓存调用日志、不缓存草稿全目录。`frozenSource.passwordCipher` 仍是现有 `SecretBox` 密文，整个 envelope 再用同一 `SecretBox` 加密；所有共享实例必须使用同一个受保护的 `LINGYE_MASTER_KEY` 或同一数据目录密钥。密钥、Redis URL 和密码不能进入日志、Git 或浏览器存储。

默认配置：

```text
LINGYE_ROUTE_CACHE_MODE=disabled|redis       # 默认 disabled；生产必须 redis
LINGYE_ROUTE_CACHE_URL=redis://...            # mode=redis 时必填；不打印
LINGYE_ROUTE_CACHE_PREFIX=lingye:published-route:v1:
LINGYE_ROUTE_CACHE_TTL_SECONDS=0              # 0 表示不自动过期，生产建议保持 0
LINGYE_ROUTE_CACHE_COMMAND_TIMEOUT_MS=100
LINGYE_ROUTE_CACHE_LEASE_SECONDS=2
LINGYE_ROUTE_CACHE_LEASE_WAIT_MS=500
LINGYE_ROUTE_CACHE_FAILURE_BACKOFF_MS=5000
```

正式调用遇到缓存客户端建立失败、连接失败、命令超时、active namespace 不存在、key miss 或载荷解密/反序列化失败时，统一返回 `ROUTE_CACHE_UNAVAILABLE`（HTTP 503），不在请求线程回读元库。管理刷新接口仍可读取元库构建缓存；Redis 恢复后在独立缓存管理页执行全量刷新重新建立 active namespace。下线/删除失效失败必须记录并告警，直到全量刷新完成前保持对应接口不可用，避免继续使用旧发布配置。

全量刷新和增量发布必须有并发围栏：刷新开始读取当前 `catalogEpoch` 并持有 Redis rebuild lease，构建期间发布/下线/删除每次提交后递增 epoch；准备切换 active namespace 前再次比较 epoch，发现变化就丢弃新 namespace 并重新读取，最多重试 2 次。单路由刷新、下线和删除使用同一路由 lease，并在写入前重新读取已提交路由，避免旧 refresh 覆盖新发布。

active namespace 额外保存 `knownPaths` 索引。请求路径不在索引中时继续返回现有 400“没有这个接口”；路径在索引中但 route bucket 缺失或 Redis 异常时才返回 `ROUTE_CACHE_UNAVAILABLE`，避免随机扫描路径把所有未知请求误报成 503。索引同时包含已发布路径和需要保留“接口还没发布”提示的草稿路径。

生产 Redis 必须使用受控内存策略（配置缓存不能被 LRU 淘汰）、AOF/RDB 持久化、TLS/ACL、连接池和故障转移；启动或 Redis 重启后 active namespace 不存在时，管理健康状态显示未就绪，正式调用保持快速失败，直到全量刷新成功。全量刷新使用批量/pipeline 和单次一致性元库读取，并限制单个 route payload 大小、总 route 数和管理操作时长。

## 4. 实施任务

### Task 1: 建立缓存后端和配置合同

**Files:**
- Modify: `server/pom.xml`
- Create: `server/src/main/java/com/lingye/server/cache/PublishedRouteCacheConfig.java`
- Create: `server/src/main/java/com/lingye/server/cache/PublishedRouteCacheStore.java`
- Create: `server/src/main/java/com/lingye/server/cache/InMemoryPublishedRouteCacheStore.java`
- Create: `server/src/main/java/com/lingye/server/cache/RedisPublishedRouteCacheStore.java`
- Create: `server/src/test/java/com/lingye/server/cache/RedisPublishedRouteCacheStoreTest.java`

- [ ] **Step 1: 先写后端合同测试。** 为 `InMemoryPublishedRouteCacheStore` 和可注入 Redis 命令假件写入以下行为：`put` 后 `get` 返回值；TTL 到期返回空；`tryAcquire` 的同一 lock 第二次返回 false；错误 token 不能释放锁；正确 token 才能释放锁；`delete` 删除完整 value。测试命令：

  ```bash
  cd /Users/yangyikang/lp/lingye/server
  mvn -q -Dtest=RedisPublishedRouteCacheStoreTest test
  ```

  预期第一次为 FAIL，原因是缓存类和合同尚不存在。

- [ ] **Step 2: 增加 Lettuce 依赖和严格配置解析。** 在 `server/pom.xml` 增加：

  ```xml
  <dependency>
    <groupId>io.lettuce</groupId>
    <artifactId>lettuce-core</artifactId>
  </dependency>
  ```

  `PublishedRouteCacheConfig` 提供 `fromEnvironment()`，实现 `mode`、URL、prefix、TTL、命令超时、lease 和管理操作失败冷却窗口的解析；TTL 允许为 0（表示不设置过期），其他数值必须为正数，设置 TTL 时不得小于 lease；Redis 模式缺 URL 直接抛出配置错误，disabled 模式不创建客户端。URL 只保存在对象中，不进入 `toString()`、异常文本和日志。

- [ ] **Step 3: 实现后端。** `PublishedRouteCacheStore` 使用以下最小签名，Redis 实现只负责字符串值和锁，不理解业务 JSON：

  ```java
  interface PublishedRouteCacheStore extends AutoCloseable {
      Optional<String> get(String key);
      void put(String key, String value, Duration ttl); // ttl=ZERO 时不设置过期
      void delete(String key);
      boolean tryAcquire(String key, String token, Duration ttl);
      void release(String key, String token);
      @Override default void close() {}
  }
  ```

  Lettuce `put` 在 ttl>0 时使用 `SET key value EX ttl`，ttl=0 时使用不带过期的 `SET`；租约使用 `SET lock token NX EX lease`，释放使用比较 token 后删除的 Lua 命令；不能用普通 `set` 伪装 NX。每个同步命令都受 `LINGYE_ROUTE_CACHE_COMMAND_TIMEOUT_MS` 限制。`InMemory...` 用带过期时间或永久项的 `ConcurrentHashMap` 实现同一合同，供无外部服务的单元测试使用。

- [ ] **Step 4: 运行后端合同测试并提交。**

  ```bash
  cd /Users/yangyikang/lp/lingye/server
  mvn -q -Dtest=RedisPublishedRouteCacheStoreTest test
  git add server/pom.xml server/src/main/java/com/lingye/server/cache server/src/test/java/com/lingye/server/cache/RedisPublishedRouteCacheStoreTest.java
  git commit -m "feat: add published route cache stores"
  ```

  预期输出为测试 PASS，提交只包含缓存后端和依赖。

### Task 2: 实现路由缓存服务、载荷保护和并发刷新

**Files:**
- Create: `server/src/main/java/com/lingye/server/cache/PublishedRouteCache.java`
- Create: `server/src/main/java/com/lingye/server/cache/RouteCacheMutationJournal.java`
- Create: `server/src/test/java/com/lingye/server/cache/PublishedRouteCacheTest.java`

- [ ] **Step 1: 写单飞、严格失败和重建测试。** 使用计数型 loader 和可控 store 覆盖：100 个相同路径的管理刷新 miss 只执行一次 loader；不同路径可以并行；正式缓存 `get` 抛异常时直接得到 `ROUTE_CACHE_UNAVAILABLE`；坏密文直接失败；租约等待期间第二个刷新请求从已写入值返回；全量重建写入不完整时 active namespace 保持不变。测试命令：

  ```bash
  cd /Users/yangyikang/lp/lingye/server
  mvn -q -Dtest=PublishedRouteCacheTest test
  ```

  预期第一次为 FAIL。

- [ ] **Step 2: 固定服务 API。** `PublishedRouteCache` 至少提供：

  ```java
  ObjectNode resolve(String requestPath);
  void refreshAfterCommit(String requestPath, Supplier<ObjectNode> authoritativeLoad);
  void invalidateAfterCommit(String requestPath);
  void apply(RouteCacheMutationJournal journal, Function<String,ObjectNode> authoritativeLoad);
  RefreshResult rebuildAll(Supplier<Map<String,ObjectNode>> authoritativeLoad);
  Map<String,Object> status();
  void close();
  ```

  `resolve` 先读取 active namespace 和路由 key；miss、namespace 缺失或缓存异常直接抛 `ROUTE_CACHE_UNAVAILABLE`，不接受元库 loader。单飞/租约只用于发布后刷新和全量重建，避免多个管理请求同时回源。`refreshAfterCommit` 和 `rebuildAll` 才能读取已提交元库；不得递归重试，不得无限 sleep。

- [ ] **Step 3: 实现安全载荷和严格可用性。** `encode/decode` 使用 `SecretBox.encrypt/decrypt` 和 Jackson；解码后的 `requestPath` 必须等于当前规范化路径，`schema` 必须为 1，否则按 `ROUTE_CACHE_UNAVAILABLE` 处理。`refreshAfterCommit` 的顺序固定为：写入当前 active namespace 的新值 → 校验写入成功；如果写入失败，发布操作返回缓存未就绪状态并告警。`invalidateAfterCommit` 删除失败必须记录 route key 并把该接口标记为缓存不可用，直到手工或全量刷新成功；正式调用不能继续使用旧值。

- [ ] **Step 4: 实现全量重建。** `rebuildAll` 生成新的 namespace UUID，使用一次元库读事务扫描所有已发布 route bucket，逐项加密写入新 namespace；写入数量、路径集合和每个 payload 的 schema 校验通过后，使用 Redis `SET prefix:active newNamespace` 原子切换。切换前正式调用继续读旧 namespace，切换后全部读取新 namespace；旧 namespace 用 `SCAN` 分批异步删除，不能先 `FLUSHDB` 或先切换空 namespace。任一写入失败不得切换 active namespace，返回失败计数和 `cacheReady=false`。

- [ ] **Step 4: 增加统计并验证。** `status()` 返回 `mode`、`healthy`、`hits`、`misses`、`backfills`、`singleFlightWaiters`、`backendFailures`、`invalidations`、`lastFailureAt`，不返回 URL、密钥或缓存值。运行：

  ```bash
  cd /Users/yangyikang/lp/lingye/server
  mvn -q -Dtest=PublishedRouteCacheTest test
  git add server/src/main/java/com/lingye/server/cache/PublishedRouteCache.java server/src/main/java/com/lingye/server/cache/RouteCacheMutationJournal.java server/src/test/java/com/lingye/server/cache/PublishedRouteCacheTest.java
  git commit -m "feat: add single-flight published route cache"
  ```

  预期所有单飞、租约、严格失败和 namespace 原子切换测试 PASS。

### Task 3: 把缓存接入外部调用读取路径

**Files:**
- Modify: `server/src/main/java/com/lingye/server/contract/Platform.java:55-143,173-219`
- Modify: `server/src/main/java/com/lingye/server/store/PostgresCatalogRepository.java:178-215`
- Modify: `server/src/main/java/com/lingye/server/contract/EndpointRoutePolicy.java`
- Modify: `server/src/test/java/com/lingye/server/contract/PublishedRouteSharedCachePostgresTest.java`

- [ ] **Step 1: 写 cache hit/miss 测试。** 以现有 `IsolatedPostgres` 和 `Platform.openPostgres` 测试夹具为基础，先发布并预热接口，再注入 `InMemoryPublishedRouteCacheStore`：首次 `openHttp` 命中 Redis 不开启元库读事务，第二次相同规范化路径仍命中且 repository 计数不增加；active namespace 中缺 key、namespace 不存在或 store 抛异常时返回 `ROUTE_CACHE_UNAVAILABLE`；同 path 下 POST/GET 共用一个 route bucket，错误方法仍返回当前“要用 X 调用”的 400。测试命令：

  ```bash
  cd /Users/yangyikang/lp/lingye/server
  mvn -q -Dtest=PublishedRouteSharedCachePostgresTest#cacheHitSkipsMetadataRead test
  ```

  预期第一次为 FAIL。

- [ ] **Step 2: 让 Platform 共享一个 owner cache。** 在 owner 构造函数中根据 `repository`、`SecretBox` 和 `PublishedRouteCacheConfig` 创建 `PublishedRouteCache`；轻量请求 `Platform(Platform owner, ObjectNode root, long started)` 只引用 `owner.routeCache`，不创建新 Redis 连接。构造失败时关闭已创建的 call log 和 cache，保留当前资源释放顺序。

- [ ] **Step 3: 替换 invocationOperation 的读取段。** 将原来的直接 `beginRead/readInvocation/commit` 抽成 `loadInvocationRoot(method,path)`，并改为：

  ```java
  String path = EndpointRoutePolicy.routingKey(rawPath);
  ObjectNode root = routeCache.resolve(path == null ? "" : path);
  return action.apply(new Platform(this, root, started));
  ```

  `loadInvocationRoot` 仍使用 `repository.beginRead()`、现有 `readInvocation(method,path)` 和 `transaction.commit()`；它只被发布后刷新和管理刷新调用，正式缓存命中完全跳过元库读取，miss 不回源。`repository == null` 保留原来的直接 `action.apply(this)` 路径；生产 `redis` 模式不允许用 disabled 代替。

- [ ] **Step 4: 保持异常和可变性合同。** cache service 返回的根对象必须先深复制；任何缓存异常不得包装成新的客户端错误。元库异常仍由当前 `invocationOperation` 抛出并由 HTTP 层映射。`PostgresCatalogRepository` 只做方法提取，不改 SQL、排序、未发布草稿 fallback 和数据源冻结逻辑。

- [ ] **Step 5: 运行专项测试。**

  ```bash
  cd /Users/yangyikang/lp/lingye/server
  mvn -q -Dtest=PublishedRouteSharedCachePostgresTest test
  mvn -q -Dtest=CustomRoutePostgresTest,NestedRequestPathTest,PublishedSourceRevisionCacheTest test
  git add server/src/main/java/com/lingye/server/contract/Platform.java server/src/main/java/com/lingye/server/store/PostgresCatalogRepository.java server/src/main/java/com/lingye/server/contract/EndpointRoutePolicy.java server/src/test/java/com/lingye/server/contract/PublishedRouteSharedCachePostgresTest.java
  git commit -m "feat: read published routes through shared cache"
  ```

  预期新专项及既有自定义路径、嵌套路径、冻结数据源回归均 PASS。

### Task 4: 把发布、下线、删除接到提交后刷新/失效

**Files:**
- Modify: `server/src/main/java/com/lingye/server/contract/Platform.java:173-190,756-780,1040-1050,1143-1245,3154-3200`
- Modify: `server/src/main/java/com/lingye/server/contract/EndpointRoutePolicy.java`
- Test: `server/src/test/java/com/lingye/server/contract/PublishedRouteSharedCachePostgresTest.java`

- [ ] **Step 1: 写 mutation journal 测试。** 先验证失败事务不触发缓存动作；成功 publish 触发旧路径删除和新路径刷新；同路径重新发布只保留新快照；offline 成功后删除 route key；endpoint delete 成功后删除 route key；应用 code 修改记录旧、新完整路径。缓存动作必须发生在 `transaction.commit()` 返回之后。

- [ ] **Step 2: 在事务内记录变更。** `catalogOperation()` 创建当前事务的 `RouteCacheMutationJournal`，提交成功后调用 `routeCache.apply(journal, path -> loadInvocationRoot("", path))`，最后在 `finally` 清空 journal。journal 固定提供 `invalidate(String path)`、`refresh(String path)`、`isEmpty()` 和 `entries()`；修改 `publishLocal`、`offlineLocal`、`deleteEndpointLocal`、`updateAppLocal`：

  ```java
  journal.invalidate(oldPath);
  journal.refresh(newPath); // 仅 publish 成功且保存成功后记录
  ```

  `publishLocal` 的新路径来自 `publishedSnapshot` 和 app code；路径变更时旧、新都记录。`offlineLocal` 和删除只记录旧路径失效。保存或校验抛异常时 journal 不执行，因此失败发布不会清掉仍然有效的旧缓存。`apply` 先合并同一路径的 invalidate/refresh 动作：publish 对新路径写入并校验，offline/delete 对旧路径删除；任何写入或删除失败都记录不可用 key，正式调用对此 key 返回 `ROUTE_CACHE_UNAVAILABLE`，不继续读取旧值。

- [ ] **Step 3: 实现提交后顺序。** `catalogOperation` 的顺序固定为 `action → transaction.commit() → apply journal → return result`。发布刷新从已提交元库重新执行一次 `readInvocation` 并 SET，确保缓存与数据库中的 revision overlay、app code、冻结 source 完全一致；不能直接把事务中可变的 Endpoint 对象塞进 Redis。缓存动作失败要记录不可用 key，并让发布结果明确返回 `cacheReady=false`；直到手工或全量刷新完成前，该接口的正式调用返回 `ROUTE_CACHE_UNAVAILABLE`。

- [ ] **Step 4: 覆盖现有删除 guard 和在途请求。** 应用删除仍遵循当前“有接口不能删”的 409 guard；删除接口若有发布快照，必须在提交后失效其 route key。调用在 `invocationOperation` 已拿到深复制 route root 后，后续 offline/delete 不影响这一次 SQL 执行，继续保留现有在途语义。

- [ ] **Step 5: 运行发布生命周期测试。**

  ```bash
  cd /Users/yangyikang/lp/lingye/server
  mvn -q -Dtest=PublishedRouteSharedCachePostgresTest test
  mvn -q -Dtest=PublishOnlySnapshotTest,PublishRevisionGuardTest,AppEndpointDeletionPostgresTest test
  git add server/src/main/java/com/lingye/server/contract/Platform.java server/src/main/java/com/lingye/server/contract/EndpointRoutePolicy.java server/src/test/java/com/lingye/server/contract/PublishedRouteSharedCachePostgresTest.java
  git commit -m "feat: refresh published route cache after catalog commit"
  ```

  预期发布、版本保护、删除 guard、失败回滚和在途调用测试均 PASS。

### Task 5: 验证并发刷新、共享实例和严格 Redis 依赖

**Files:**
- Modify: `server/src/test/java/com/lingye/server/contract/PublishedRouteSharedCachePostgresTest.java`

- [ ] **Step 1: 验证进程内单飞。** 发布一个接口并触发管理刷新，使用 64 个虚拟线程同时刷新同一路径；repository 计数必须只增加一次，64 个刷新请求都拿到同一个 revision。缓存已预热后再并发调用，64 次请求全部命中 Redis。测试不执行真实业务写 SQL，沿用现有 mock `SqlSession`。

- [ ] **Step 2: 验证跨 Platform 共享。** 用同一隔离元库、同一个 `InMemoryPublishedRouteCacheStore` 和两个 `Platform`：A 发布后调用，B 首次调用命中共享 value；A 重新发布后 B 只能读新 revision；A 下线或删除后 B 返回未发布/不存在；两个实例的本地单飞不会破坏共享值。

- [ ] **Step 3: 验证严格失败和全量恢复。** 让 fake store 的 `get`、`put`、`delete`、lease 命令分别抛超时：正式调用快速返回 `ROUTE_CACHE_UNAVAILABLE`；发布或下线返回 `cacheReady=false`/失效告警；恢复 store 后调用全量刷新，确认新 namespace 切换成功，接口恢复。检查没有请求级元库回源、无限重试、递归栈增长或线程泄漏。

- [ ] **Step 4: 验证运行边界。** 缓存命中时关闭元库连接，已发布调用仍可继续执行；清空 active namespace 或停止 Redis 后验证快速返回 `ROUTE_CACHE_UNAVAILABLE`；Redis 恢复并全量刷新后调用恢复。验证业务库 SQL 执行次数只由调用次数决定，缓存没有保存结果。

- [ ] **Step 5: 运行专项和全量后端验证。**

  ```bash
  cd /Users/yangyikang/lp/lingye/server
  mvn -q -Dtest=PublishedRouteSharedCachePostgresTest,PublishedRouteCacheTest,RedisPublishedRouteCacheStoreTest test
  mvn -q clean verify
  ```

  预期专项全部 PASS，随后 `clean verify` 通过；若隔离 PostgreSQL 不可用，必须保留失败输出并先修复测试环境，不能把跳过写成通过。

### Task 6: 增加旧平台风格的手工刷新入口和独立缓存管理页

前端文件由用户指定的实际 agy CLI 在工作目录 `/Users/yangyikang/lp/lingye/frontend` 实施；不使用普通子代理替代 agy。后端接口、合同和测试由本计划的后端步骤完成，前端完成后由主任务整合并统一验证。

**Files:**
- Modify: `server/src/main/java/com/lingye/server/contract/Platform.java`
- Modify: `server/src/main/java/com/lingye/server/contract/ContractServer.java`
- Modify: `frontend/src/api/client.ts`
- Create: `frontend/src/views/CacheManagementView.vue`
- Create: `frontend/src/views/CacheManagementView.test.ts`
- Modify: `frontend/src/views/EditorView.vue`
- Modify: `frontend/src/views/AppApisView.vue`
- Modify: `frontend/src/views/EditorView.cache.test.ts`
- Modify: `frontend/src/views/AppApisView.cache.test.ts`
- Modify: `frontend/src/api/client.test.ts`

- [ ] **Step 1: 先写后端管理入口测试。** 为已发布接口调用 `POST /api/apps/{appId}/endpoints/{endpointId}/cache/refresh`，断言只刷新对应完整路由路径，不修改草稿、revision、发布状态或业务 SQL；未发布接口返回 409。再调用 `POST /api/cache/published/refresh-all`，断言所有已发布 route bucket 写入新 namespace、active namespace 最后切换、数量一致；中途写入失败时旧 namespace 仍可读。生产 Redis 不可用时返回 `cacheReady=false`，不声称已恢复。

- [ ] **Step 2: 实现 Platform 手工刷新。** 增加 `refreshPublishedRouteCache(String appId, String endpointId)` 和 `refreshAllPublishedRouteCache()`：前者在目录只读上下文中确认接口存在且已发布，计算完整 request path，调用缓存服务的强制 `refreshAfterCommit`；后者使用一次元库读事务扫描全部已发布 route bucket，调用 `rebuildAll`。返回 `requestPath`/`routeCount`、`publishedRevisionId`、`enabled`、`cacheReady`、`activeNamespace` 和 `message`。缓存后端失败不改变数据库状态，但不返回“已恢复”；该入口只允许管理层调用，生产接入统一登录后必须复用管理权限校验。

- [ ] **Step 3: 增加 HTTP 路由和前端 API。** 在 `ContractServer` 增加精确路由：

  ```java
  if ("POST".equals(method)
          && path.matches("/api/apps/[^/]+/endpoints/[^/]+/cache/refresh")) {
      return platform.refreshPublishedRouteCache(seg(path, 3), seg(path, 5));
  }
  if ("POST".equals(method) && "/api/cache/published/refresh-all".equals(path)) {
      return platform.refreshAllPublishedRouteCache();
  }
  ```

  在 `frontend/src/api/client.ts` 增加 `refreshPublishedRouteCache(appId, endpointId)` 和 `refreshAllPublishedRouteCache()`，使用 `POST`、无业务 body，并保留后端返回的 `cacheReady`、`activeNamespace`、`routeCount` 和 `message`。

- [x] **Step 4: 增加独立缓存管理页。** 新增 `/cache-management`，按应用、关键字和缓存状态筛选已发布接口，支持单接口、选中接口和全量刷新，摘要显示累计命中率与最近刷新；`AppApisView.vue` 和 `EditorView.vue` 不再展示刷新按钮。Redis 不可用或写入不完整时提示“缓存未恢复，请检查 Redis 后重试”，不得提示已经回源。

- [x] **Step 5: 写前端回归并运行。** `CacheManagementView.test.ts` 覆盖累计命中率/最近刷新口径、已发布接口筛选、单接口和全量刷新；`EditorView.cache.test.ts` 与 `AppApisView.cache.test.ts` 断言旧入口不再展示刷新按钮。`npm test` 已通过 55 个测试文件/673 项测试，`npm run build` 已通过。

  ```bash
  cd /Users/yangyikang/lp/lingye/frontend
  npm run test -- src/api/client.test.ts src/views/EditorView.cache.test.ts src/views/AppApisView.cache.test.ts
  npm run build
  ```

  预期定向测试和构建 PASS；提交：

  ```bash
  git add server/src/main/java/com/lingye/server/contract/Platform.java server/src/main/java/com/lingye/server/contract/ContractServer.java frontend/src/api/client.ts frontend/src/api/client.test.ts frontend/src/views/EditorView.vue frontend/src/views/EditorView.cache.test.ts frontend/src/views/AppApisView.vue frontend/src/views/AppApisView.cache.test.ts
  git commit -m "feat: add manual published route cache refresh"
  ```

### Task 7: 文档、配置和可观测性收口

**Files:**
- Create: `docs/设计/2026-10-18-已发布接口共享缓存合同.md`
- Create: `docs/改造/2026-10-18-已发布接口共享缓存验收.md`
- Modify: `docs/计划索引.md`
- Modify: `docs/项目现状.md`

- [ ] **Step 1: 写设计合同。** 记录 cache key、route bucket、载荷字段、加密和同 master key 要求、发布后刷新、下线/删除失效、单飞/lease、旁路、TTL、不开启结果缓存和不默认 stale-if-error。明确旧平台源码只足以证明 SQL 配置缓存和 reload 模式，不能把它表述成完整路由缓存实现。

- [ ] **Step 2: 记录配置与运行核对。** 在项目现状和验收文档中写入 `LINGYE_ROUTE_CACHE_*` 配置、当前是否开启、Redis endpoint 只写脱敏标识、测试命令和结果来源。记录缓存命中、全量刷新 route count、失效失败、严格错误和元库管理读取计数，不能把历史测试数量写成此次复跑结果。

- [ ] **Step 3: 补计划索引。** 在 `docs/计划索引.md` 的“全部实施计划”增加“2026-10-18 已发布接口共享缓存”，状态先写“待实施”；实现完成后再改为“已实现，证据见验收”。

- [ ] **Step 4: 运行文档链接核对并提交。**

  ```bash
  cd /Users/yangyikang/lp/lingye
  rg -n "2026-10-18|已发布接口共享缓存|PublishedRoute" docs server/src/main/java
  git diff --check
  git add docs/设计/2026-10-18-已发布接口共享缓存合同.md docs/改造/2026-10-18-已发布接口共享缓存验收.md docs/计划索引.md docs/项目现状.md
  git commit -m "docs: document published route cache contract"
  ```

  预期路径、链接标题和配置名一致，`git diff --check` 无输出。

### Task 8: 本机启用前的验收与回滚门槛

**Files:**
- No source changes; use the built release and protected local runtime configuration.

- [ ] **Step 1: 先以 disabled 模式启动新 release。** 核对 Git HEAD、`target/classes`、实际 PID、启动命令、工作目录、监听端口和 LaunchAgent 托管关系；确认既有 PostgreSQL、master.key、catalog.env 和业务数据目录不变。运行管理健康检查和现有外部调用回归，不执行用户业务写 SQL。

- [ ] **Step 2: 再以 redis 模式做小范围验证。** 在受保护环境变量中设置 `LINGYE_ROUTE_CACHE_MODE=redis`、Redis URL 和既有 master key；先验证 Redis ping、全量刷新 route count、缓存命中计数、发布后 revision、下线后 400、删除后不存在、Redis 停止后的 `ROUTE_CACHE_UNAVAILABLE`，恢复 Redis 后再验证一键全量刷新恢复调用。缓存服务不可用不能阻断管理进程启动，但正式调用必须快速失败。

- [ ] **Step 3: 设定上线监控门槛。** 观察元库管理读事务/连接占用、缓存命中率、全量刷新耗时、backend failure、失效失败和单飞等待；失效失败或严格错误持续增长时暂停发布并恢复 Redis，执行一键全量刷新，确认 active namespace 和 route count 正确。缓存只减少元库压力，不把压测样本外推为业务 QPS 保证。

- [ ] **Step 4: 完成验收记录后再更新项目现状。** 只有专项测试、`clean verify`、本机运行核对和故障注入均有实际输出时，才把计划索引和项目现状标为已实现；不启动屏幕控制，不改前端，不推送远程。

## 5. 验收标准

完成实现后必须同时满足：

1. PostgreSQL 模式同一路径的 cache hit 不开启元库读事务；缓存 miss、Redis 故障或坏载荷返回 `ROUTE_CACHE_UNAVAILABLE`，不在请求链路形成元库回源。
2. 发布事务提交成功后，旧路径被删除、新路径从已提交元库读取并预热；失败发布不改变旧缓存；下线和删除提交成功后 route key 失效。
3. 独立缓存管理页按应用、关键字和缓存状态筛选已发布接口，支持单接口、选中接口和全量刷新；手工刷新只作用于缓存，不改变草稿、测试、发布版本或业务 SQL；应用接口列表和接口详情不显示刷新按钮。
4. 同一共享后端的两个 `Platform` 看到相同 revision；缓存没有配置、不可达、超时、坏密文或写入失败时，正式调用快速返回 `ROUTE_CACHE_UNAVAILABLE`，管理端能通过全量刷新恢复；发布/下线结果明确带 `cacheReady`。
5. 缓存命中返回的是深复制的发布路由根对象；在途请求继续执行已捕获快照；没有缓存业务 SQL 结果，也没有把明文数据库密码写进共享缓存。
6. 现有 `PublishOnlySnapshotTest`、`PublishRevisionGuardTest`、`CustomRoutePostgresTest`、`NestedRequestPathTest`、`AppEndpointDeletionPostgresTest`、前端缓存按钮测试和完整 `mvn clean verify` 通过。
7. 运行文档记录真实配置和证据，项目现状明确当前是单用户开发模式还是已配置共享 Redis；生产多实例仍要求所有实例共享 master key、Redis namespace 和明确的失效失败监控。

## 6. 自审结果

- 需求覆盖：发布成功刷新在 Task 4；下线/删除失效在 Task 4；共享缓存和跨实例在 Task 1、3、5；并发刷新和严格失败在 Task 2、5；全量恢复和手工刷新接口、独立缓存管理页在 Task 6；文档和运行核对在 Task 7、8。
- 未复制旧平台的非原子全量回填、伪 NX 锁和无限递归重试；没有把查询结果加入缓存范围。
- 类型一致性：`PublishedRouteCache.resolve/refreshAfterCommit/invalidateAfterCommit`、`PublishedRouteCacheStore` 方法、`RouteCacheMutationJournal` 和 `Platform` 提交后调用在所有任务中使用同一命名。
- 已修改后端、前端和验收文档；未重启现有服务、未启动屏幕控制、未推送远端。生产 Redis 配置与真实业务 SQL 仍待上线前受保护环境验收。
