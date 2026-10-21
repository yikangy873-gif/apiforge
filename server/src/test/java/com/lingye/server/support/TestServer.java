package com.lingye.server.support;

import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.bootstrap.web.PublicHttpConnector;
import com.lingye.server.bootstrap.web.PublicHttpsConnector;
import com.lingye.server.contract.Platform;
import com.lingye.server.files.FileResourceProperties;
import com.lingye.server.http.HttpsSettings;
import com.lingye.server.http.PublicHttpSettings;
import com.lingye.server.http.RequestAdmission;
import com.lingye.server.sqlagent.SqlAgentSettings;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * 测试用后端：在 Boot 入口上挂载调用方提供的 Platform（含桩件），与原 ContractServer 的构造与生命周期一致。
 * stop() 关闭 Spring 上下文后再关闭 Platform，与旧入口 stop() 的语义相同。
 */
public final class TestServer implements AutoCloseable {
    private final Platform platform;
    private final RequestAdmission.Limits limits;
    private final SqlAgentSettings sqlAgent;
    private final FileResourceProperties files;
    private final HttpsSettings https;
    private final PublicHttpSettings http;
    private final AtomicBoolean stopped = new AtomicBoolean();
    private ConfigurableApplicationContext context;

    public TestServer(Platform platform) { this(platform, RequestAdmission.Limits.configured()); }

    public TestServer(Platform platform, RequestAdmission.Limits limits) { this(platform, limits, SqlAgentSettings.configured()); }

    public TestServer(Platform platform, RequestAdmission.Limits limits, SqlAgentSettings sqlAgent) {
        this(platform, limits, sqlAgent, FileResourceProperties.configured());
    }

    public TestServer(Platform platform, RequestAdmission.Limits limits, SqlAgentSettings sqlAgent, FileResourceProperties files) {
        this(platform, limits, sqlAgent, files, HttpsSettings.configured());
    }

    public TestServer(Platform platform, RequestAdmission.Limits limits, SqlAgentSettings sqlAgent, FileResourceProperties files,
                      HttpsSettings https) {
        this(platform, limits, sqlAgent, files, https, PublicHttpSettings.configured());
    }

    public TestServer(Platform platform, RequestAdmission.Limits limits, SqlAgentSettings sqlAgent, FileResourceProperties files,
                      HttpsSettings https, PublicHttpSettings http) {
        this.platform = platform;
        this.limits = limits;
        this.sqlAgent = sqlAgent;
        this.files = files;
        this.https = https;
        this.http = http;
    }

    public Platform platform() { return platform; }

    /** 启动失败时抛出根因（端口占用等 IOException、配置校验 IllegalArgumentException），与旧入口一致。 */
    public int start(int port) throws java.io.IOException {
        if (stopped.get()) throw new IllegalStateException("Server already stopped");
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("server.port", port);
        props.put("server.address", "127.0.0.1");
        props.put("spring.main.banner-mode", "off");
        props.put("logging.level.org.springframework", "WARN");
        props.put("logging.level.org.apache", "WARN");
        props.put("lingye.data", platform.dataDirectory().toAbsolutePath().toString());
        props.put("lingye.http.management-limit", limits.management());
        props.put("lingye.http.execution-limit", limits.execution());
        props.put("lingye.http.published-limit", limits.published());
        props.put("lingye.http.metadata-limit", limits.metadata());
        props.put("lingye.http.drain-timeout-ms", limits.drainTimeout().toMillis());
        props.put("spring.lifecycle.timeout-per-shutdown-phase", limits.drainTimeout().toMillis() + "ms");
        props.put("lingye.files.storage", files.getStorage());
        props.put("lingye.files.max-bytes", files.getMaxBytes());
        props.put("lingye.files.total-bytes", files.getTotalBytes());
        props.put("lingye.files.max-count", files.getMaxCount());
        props.put("lingye.files.min-free-bytes", files.getMinFreeBytes());
        props.put("lingye.files.orphan-grace-seconds", files.getOrphanGraceSeconds());
        props.put("lingye.files.access-token", files.getAccessToken());
        // 命令行参数优先于 application.yml 的环境变量占位符；properties() 只是最低优先级默认值。
        String[] args = props.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        try {
            context = new SpringApplicationBuilder(LingyeApplication.class)
                    .initializers(ctx -> {
                        var beans = ctx.getBeanFactory();
                        beans.registerSingleton("platform", platform);
                        beans.registerSingleton("sqlAgentSettings", sqlAgent);
                        beans.registerSingleton("httpsSettings", https);
                        beans.registerSingleton("publicHttpSettings", http);
                    })
                    .run(args);
        } catch (RuntimeException error) {
            stop();
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof java.io.IOException io) throw io;
                if (cause instanceof IllegalArgumentException invalid) throw invalid;
                // Tomcat 端口绑定失败只给出 WebServerException，不带底层 IOException。
                if (cause instanceof org.springframework.boot.web.server.WebServerException web) {
                    throw new java.net.BindException(web.getMessage());
                }
            }
            throw error;
        }
        return ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    /** 实际绑定的对外 HTTPS 端口。未启用或尚未启动时失败。 */
    public int httpsPort() {
        int port = context == null ? -1 : context.getBean(PublicHttpsConnector.class).port();
        if (port <= 0) throw new IllegalStateException("HTTPS 未启用");
        return port;
    }

    public String httpsUrl() {
        String host = https.bind();
        if (host.indexOf(':') >= 0 && !host.startsWith("[")) host = "[" + host + "]";
        return "https://" + host + ":" + httpsPort();
    }

    /** 实际绑定的对外 HTTP 业务端口。未启用或尚未启动时失败。 */
    public int publicHttpPort() {
        int port = context == null ? -1 : context.getBean(PublicHttpConnector.class).port();
        if (port <= 0) throw new IllegalStateException("对外 HTTP 端口未启用");
        return port;
    }

    public void stop() {
        if (!stopped.compareAndSet(false, true)) return;
        try { if (context != null) context.close(); }
        finally { platform.close(); }
    }

    @Override public void close() { stop(); }
}
