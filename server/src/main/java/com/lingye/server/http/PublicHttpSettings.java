package com.lingye.server.http;

import java.net.InetAddress;
import java.util.Map;

/**
 * 对外业务 HTTP。总开关关闭时不读取端口、监听地址和调用地址前缀。
 * 只放行已发布且协议允许 HTTP 的业务调用。
 */
public final class PublicHttpSettings {
    public static final int DEFAULT_PORT = 18090;
    public static final String DEFAULT_BIND = "0.0.0.0";

    private final boolean enabled;
    private final int port;
    private final String bind;
    private final InetAddress bindAddress;
    private final String publicBaseUrl;

    private PublicHttpSettings(boolean enabled, int port, String bind, InetAddress bindAddress, String publicBaseUrl) {
        this.enabled = enabled;
        this.port = port;
        this.bind = bind;
        this.bindAddress = bindAddress;
        this.publicBaseUrl = publicBaseUrl;
    }

    public static PublicHttpSettings configured() { return from(System.getenv()); }

    public static PublicHttpSettings disabled() {
        return new PublicHttpSettings(false, DEFAULT_PORT, DEFAULT_BIND, null, null);
    }

    public static PublicHttpSettings from(Map<String, String> environment) {
        if (environment == null || !PublicListenerSettings.flag(environment.get("LINGYE_PUBLIC_HTTP_ENABLED"), "LINGYE_PUBLIC_HTTP_ENABLED"))
            return disabled();
        int port = PublicListenerSettings.port(environment.get("LINGYE_PUBLIC_HTTP_PORT"), DEFAULT_PORT, "对外 HTTP 端口必须是 0 到 65535 的整数");
        String bind = text(environment.get("LINGYE_PUBLIC_HTTP_BIND"), DEFAULT_BIND);
        InetAddress address = PublicListenerSettings.bindAddress(bind, "对外 HTTP 监听地址无效");
        String baseUrl = PublicListenerSettings.baseUrl(environment.get("LINGYE_PUBLIC_HTTP_BASE_URL"), "http");
        return new PublicHttpSettings(true, port, bind, address, baseUrl);
    }

    public boolean enabled() { return enabled; }
    public int port() { return port; }
    public String bind() { return bind; }
    public InetAddress bindAddress() { return bindAddress; }
    /** 已去掉末尾斜杠；未启用或未配置时为 null。 */
    public String publicBaseUrl() { return publicBaseUrl; }

    @Override public String toString() {
        return "PublicHttpSettings[enabled=" + enabled + ",port=" + port + ",bind=" + bind + "]";
    }

    private static String text(String raw, String fallback) { return raw == null || raw.isBlank() ? fallback : raw.trim(); }
}
