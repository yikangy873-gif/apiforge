package com.lingye.server.bootstrap;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 对外业务 HTTP。字段保持字符串，关闭时不把端口等转换成数值。 */
@ConfigurationProperties(prefix = "lingye.public-http")
public class LingyePublicHttpProperties {
    private String enabled = "false";
    private String port = "";
    private String bind = "";
    private String baseUrl = "";

    public String getEnabled() { return enabled; }
    public void setEnabled(String enabled) { this.enabled = enabled; }
    public String getPort() { return port; }
    public void setPort(String port) { this.port = port; }
    public String getBind() { return bind; }
    public void setBind(String bind) { this.bind = bind; }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl == null ? "" : baseUrl; }
}
