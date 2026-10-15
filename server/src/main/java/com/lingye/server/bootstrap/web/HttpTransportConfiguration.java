package com.lingye.server.bootstrap.web;

import com.lingye.server.http.HttpTransport;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Bound header/body inactivity and close rejected uploads without consuming their remaining bytes. */
@Component
public final class HttpTransportConfiguration implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    private final Environment environment;
    public HttpTransportConfiguration(Environment environment) { this.environment = environment; }

    @Override public void customize(TomcatServletWebServerFactory factory) {
        int seconds = setting("read-timeout-seconds", "readTimeoutSeconds", "READ_TIMEOUT_SECONDS", 10);
        int connections = setting("max-connections", "maxConnections", "MAX_CONNECTIONS", 256);
        int timeout = Math.multiplyExact(seconds, 1000);
        factory.addConnectorCustomizers(connector -> {
            if (connector.getProtocolHandler() instanceof AbstractHttp11Protocol<?> protocol) {
                protocol.setConnectionTimeout(timeout);
                protocol.setKeepAliveTimeout(timeout);
                protocol.setDisableUploadTimeout(false);
                protocol.setConnectionUploadTimeout(timeout);
                protocol.setMaxConnections(connections);
                // RequestAdmissionFilter returns 429 before reading the body. Do not wait for it.
                protocol.setMaxSwallowSize(0);
            }
        });
    }

    private int setting(String key, String property, String environmentName, int fallback) {
        int value = environment.getProperty("lingye.http." + key, Integer.class,
                HttpTransport.setting(property, environmentName, fallback));
        if (value < 1) throw new IllegalArgumentException("HTTP transport limits must be positive: " + key);
        return value;
    }
}
