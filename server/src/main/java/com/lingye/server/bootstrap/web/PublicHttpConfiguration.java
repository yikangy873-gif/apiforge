package com.lingye.server.bootstrap.web;

import com.lingye.server.bootstrap.LingyePublicHttpProperties;
import com.lingye.server.http.HttpsSettings;
import com.lingye.server.http.PublicHttpSettings;
import com.lingye.server.http.PublicListenerSettings;
import com.lingye.server.http.PublicListeners;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.catalina.connector.Connector;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 在本机 HTTP 与对外 HTTPS 之外，追加只承载已发布业务接口的 HTTP 连接器。 */
@Configuration
public class PublicHttpConfiguration {
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    PublicHttpSettings publicHttpSettings(LingyePublicHttpProperties http) {
        Map<String, String> values = new LinkedHashMap<>();
        String enabled = http.getEnabled();
        if (enabled != null) values.put("LINGYE_PUBLIC_HTTP_ENABLED", enabled);
        // 关闭时不把端口、监听地址和调用地址前缀交给加载器。
        if (PublicListenerSettings.flag(enabled, "LINGYE_PUBLIC_HTTP_ENABLED")) {
            put(values, "LINGYE_PUBLIC_HTTP_PORT", http.getPort());
            put(values, "LINGYE_PUBLIC_HTTP_BIND", http.getBind());
            put(values, "LINGYE_PUBLIC_HTTP_BASE_URL", http.getBaseUrl());
        }
        return PublicHttpSettings.from(values);
    }

    @Bean
    PublicHttpConnector publicHttpConnector() { return new PublicHttpConnector(); }

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> publicHttpConnectorCustomizer(
            PublicHttpSettings http, HttpTransportConfiguration transport, PublicHttpConnector marker) {
        return factory -> {
            if (!http.enabled()) return;
            Connector connector = new Connector(DeadlineHttp11NioProtocol.class.getName());
            connector.setScheme("http");
            connector.setSecure(false);
            connector.setPort(http.port());
            if (!(connector.getProtocolHandler() instanceof AbstractHttp11Protocol<?> protocol))
                throw new IllegalStateException("对外 HTTP 连接器协议不可用");
            protocol.setAddress(http.bindAddress());
            transport.apply(protocol);
            marker.attach(connector);
            factory.addAdditionalConnectors(connector);
        };
    }

    /** 本机端口、对外 HTTPS 和对外 HTTP 不能占用同一个非零端口。0 表示临时端口，不参与比较。 */
    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> publicListenerPorts(
            HttpsSettings https, PublicHttpSettings http) {
        return factory -> PublicListeners.ensureDistinct(factory.getPort(), https, http);
    }

    private static void put(Map<String, String> values, String key, String value) {
        if (value != null) values.put(key, value);
    }
}
