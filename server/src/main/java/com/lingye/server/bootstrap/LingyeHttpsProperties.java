package com.lingye.server.bootstrap;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 对外业务 HTTPS。字段保持字符串，关闭时不把端口等转换成数值。 */
@ConfigurationProperties(prefix = "lingye.https")
public class LingyeHttpsProperties {
    private String enabled = "false";
    private String port = "";
    private String bind = "";
    private String cert = "";
    private String key = "";
    private String keyPassword = "";
    private String keystore = "";
    private String keystorePassword = "";
    private String clientAuth = "";
    private String clientCa = "";
    /** 发布后展示的 HTTPS 调用地址前缀。关闭监听时仍然读取，且只允许 https。 */
    private String baseUrl = "";

    public String getEnabled() { return enabled; }
    public void setEnabled(String enabled) { this.enabled = enabled; }
    public String getPort() { return port; }
    public void setPort(String port) { this.port = port; }
    public String getBind() { return bind; }
    public void setBind(String bind) { this.bind = bind; }
    public String getCert() { return cert; }
    public void setCert(String cert) { this.cert = cert; }
    public String getKey() { return key; }
    public void setKey(String key) { this.key = key; }
    public String getKeyPassword() { return keyPassword; }
    public void setKeyPassword(String keyPassword) { this.keyPassword = keyPassword; }
    public String getKeystore() { return keystore; }
    public void setKeystore(String keystore) { this.keystore = keystore; }
    public String getKeystorePassword() { return keystorePassword; }
    public void setKeystorePassword(String keystorePassword) { this.keystorePassword = keystorePassword; }
    public String getClientAuth() { return clientAuth; }
    public void setClientAuth(String clientAuth) { this.clientAuth = clientAuth; }
    public String getClientCa() { return clientCa; }
    public void setClientCa(String clientCa) { this.clientCa = clientCa; }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl == null ? "" : baseUrl; }
}
