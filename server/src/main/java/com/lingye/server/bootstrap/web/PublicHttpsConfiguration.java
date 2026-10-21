package com.lingye.server.bootstrap.web;

import com.lingye.server.bootstrap.LingyeHttpsProperties;
import com.lingye.server.http.HttpsSettings;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.catalina.connector.Connector;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 在原 HTTP 连接器之外追加只承载已发布业务接口的 HTTPS 连接器。 */
@Configuration
public class PublicHttpsConfiguration {
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    HttpsSettings httpsSettings(LingyeHttpsProperties https) {
        Map<String, String> values = new LinkedHashMap<>();
        if (https.getBaseUrl() != null) values.put("LINGYE_HTTPS_BASE_URL", https.getBaseUrl());
        String enabled = https.getEnabled();
        if (enabled != null) values.put("LINGYE_HTTPS_ENABLED", enabled);
        // 关闭时不把证书、端口和口令交给加载器。
        if (HttpsSettings.requested(enabled)) {
            put(values, "LINGYE_HTTPS_PORT", https.getPort());
            put(values, "LINGYE_HTTPS_BIND", https.getBind());
            put(values, "LINGYE_HTTPS_CERT", https.getCert());
            put(values, "LINGYE_HTTPS_KEY", https.getKey());
            put(values, "LINGYE_HTTPS_KEY_PASSWORD", https.getKeyPassword());
            put(values, "LINGYE_HTTPS_KEYSTORE", https.getKeystore());
            put(values, "LINGYE_HTTPS_KEYSTORE_PASSWORD", https.getKeystorePassword());
            put(values, "LINGYE_HTTPS_CLIENT_AUTH", https.getClientAuth());
            put(values, "LINGYE_HTTPS_CLIENT_CA", https.getClientCa());
        }
        return HttpsSettings.from(values);
    }

    @Bean
    PublicHttpsConnector publicHttpsConnector() { return new PublicHttpsConnector(); }

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> publicHttpsConnectorCustomizer(
            HttpsSettings https, HttpTransportConfiguration transport, PublicHttpsConnector marker) {
        return factory -> {
            if (!https.enabled()) return;
            Connector connector = new Connector(DeadlineHttp11NioProtocol.class.getName());
            connector.setScheme("https");
            connector.setSecure(true);
            connector.setPort(https.port());
            if (!(connector.getProtocolHandler() instanceof AbstractHttp11Protocol<?> protocol))
                throw new IllegalStateException("HTTPS 连接器协议不可用");
            protocol.setAddress(https.bindAddress());
            protocol.setSSLEnabled(true);
            transport.apply(protocol);
            SSLHostConfig host = new SSLHostConfig();
            host.setProtocols(HttpsSettings.ENABLED_PROTOCOLS);
            SSLHostConfigCertificate certificate = new SSLHostConfigCertificate(host, SSLHostConfigCertificate.Type.UNDEFINED);
            certificate.setCertificateKeystore(https.keyStore());
            certificate.setCertificateKeystorePassword(https.keyStorePassword());
            certificate.setCertificateKeyPassword(https.keyStorePassword());
            certificate.setCertificateKeyAlias(https.keyAlias());
            certificate.setCertificateKeystoreType(https.keyStore().getType());
            host.addCertificate(certificate);
            if (https.needClientAuth()) {
                host.setCertificateVerification("required");
                host.setTrustStore(https.trustStore());
            }
            protocol.addSslHostConfig(host);
            marker.attach(connector);
            factory.addAdditionalConnectors(connector);
        };
    }

    private static void put(Map<String, String> values, String key, String value) {
        if (value != null) values.put(key, value);
    }
}
