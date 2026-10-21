package com.lingye.server.bootstrap.web;

import com.lingye.server.http.HttpTransport;
import com.lingye.server.http.ResponseIoGuard;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Bean;

/** Bound header/body inactivity; rejected input is discarded only within the explicit I/O guard. */
@Component
public final class HttpTransportConfiguration implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    private final Environment environment;
    public HttpTransportConfiguration(Environment environment) { this.environment = environment; }

    @Override public void customize(TomcatServletWebServerFactory factory) {
        factory.setProtocol(DeadlineHttp11NioProtocol.class.getName());
        factory.addConnectorCustomizers(connector -> {
            if (connector.getProtocolHandler() instanceof AbstractHttp11Protocol<?> protocol) apply(protocol);
        });
    }

    /** 主 HTTP 连接器与对外 HTTPS 连接器使用同一组超时和连接上限。 */
    public void apply(AbstractHttp11Protocol<?> protocol) {
        int seconds = setting("read-timeout-seconds", "readTimeoutSeconds", "READ_TIMEOUT_SECONDS", 10);
        int connections = setting("max-connections", "maxConnections", "MAX_CONNECTIONS", 256);
        int timeout = Math.multiplyExact(seconds, 1000);
        protocol.setConnectionTimeout(timeout);
        protocol.setKeepAliveTimeout(timeout);
        protocol.setDisableUploadTimeout(false);
        protocol.setConnectionUploadTimeout(timeout);
        protocol.setMaxConnections(connections);
        // Do not add an implicit swallow after the filter's explicit bounded discard.
        protocol.setMaxSwallowSize(0);
    }

    @Bean public ResponseIoGuard responseIoGuard() {
        return new ResponseIoGuard(new ResponseIoGuard.Settings(
                setting("write-timeout-ms", "writeTimeoutMs", "WRITE_TIMEOUT_MS", 15_000),
                setting("rejected-drain-timeout-ms", "rejectedDrainTimeoutMs", "REJECTED_DRAIN_TIMEOUT_MS", 250),
                setting("rejected-drain-bytes", "rejectedDrainBytes", "REJECTED_DRAIN_BYTES", 1_000_001),
                setting("max-connections", "maxConnections", "MAX_CONNECTIONS", 256)));
    }

    private int setting(String key, String property, String environmentName, int fallback) {
        int value = environment.getProperty("lingye.http." + key, Integer.class,
                HttpTransport.setting(property, environmentName, fallback));
        if (value < 1) throw new IllegalArgumentException("HTTP transport limits must be positive: " + key);
        return value;
    }
}
