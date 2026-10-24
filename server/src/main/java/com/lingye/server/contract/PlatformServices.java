package com.lingye.server.contract;

import com.lingye.server.cache.PublishedRouteCache;
import com.lingye.server.datasource.AuditLog;
import com.lingye.server.datasource.BusinessExecutionSettings;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.SecretBox;
import com.lingye.server.datasource.SourceAdmission;
import com.lingye.server.datasource.VersionRegistry;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Platform 的进程内共享依赖：元库仓储、业务连接池与准入、密钥、审计、调用日志、路由缓存、幂等、调用地址等。
 * 由主实例构造时一次性填写，此后只读；每个请求视图引用同一份，不再逐字段复制。
 * 目录状态（应用、数据源、接口）与请求级信息不在这里。
 */
final class PlatformServices {
    com.lingye.server.store.CatalogRepository repository;
    com.lingye.server.datasource.HikariBusinessDataSourcePool.SimpleRegistry pools;
    BusinessExecutionSettings businessSettings;
    SourceAdmission sourceAdmission;
    Path dataDir;
    Path file;
    Path errorLog;
    int callLogMax;
    SecretBox secrets;
    AuditLog audit;
    ConnectionTester connections;
    VersionRegistry versions;
    Platform.SessionOpener sessions;
    boolean pooledSessions;
    final ObjectMapper mapper = new ObjectMapper();
    final ResponseRenderer renderer = new ResponseRenderer(mapper);
    com.lingye.server.transform.GroovyHttpClient groovyHttp;
    String groovyRuntimeId;
    com.lingye.server.store.DurableCallLogStore callLogs;
    /** 调用日志写入 PostgreSQL 的后台组件；未启用 LINGYE_CALL_LOG_STORE=postgres 时为 null。 */
    com.lingye.server.calllog.CallLogDatabase callLogDatabase;
    /** 受信代理名单（LINGYE_TRUSTED_PROXIES），用于取真实客户端 IP。 */
    com.lingye.server.http.TrustedProxies trustedProxies;
    CallLogQueries callLogQueries;
    /** 对外协议地址：绑定端口可在启动后填上，请求视图读到的是同一份。 */
    final CallAddresses addresses = new CallAddresses();
    /** 连接测试证明（进程级）：记录与读取都在主实例锁内。 */
    final ConnectionProofs proofs = new ConnectionProofs();
    PublishedRouteCache routeCache;
    com.lingye.server.cache.RouteCacheRecoveryCoordinator routeRecovery;
    AtomicReference<com.lingye.server.idempotency.InvocationIdempotency> invocationIdempotency;
    /** 后台清理过期的已完成幂等记录（每 5 分钟一轮）；只在主实例上启动。 */
    com.lingye.server.idempotency.IdempotencyRetention idempotencyRetention;
    boolean requireIdempotencyKey;
}
