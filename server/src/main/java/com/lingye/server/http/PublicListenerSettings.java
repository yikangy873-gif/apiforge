package com.lingye.server.http;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;

/** 对外 HTTPS 与对外 HTTP 共用的端口、监听地址和调用地址前缀校验。 */
public final class PublicListenerSettings {
    private PublicListenerSettings() {}

    /** 只接受 true / false（空白视为 false）。其它取值在启动时失败。 */
    public static boolean flag(String raw, String name) {
        if (raw == null || raw.isBlank() || "false".equalsIgnoreCase(raw.trim())) return false;
        if ("true".equalsIgnoreCase(raw.trim())) return true;
        throw new IllegalArgumentException(name + " 只能是 true 或 false");
    }

    public static int port(String raw, int fallback, String invalidMessage) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            int port = Integer.parseInt(raw.trim());
            if (port < 0 || port > 65535) throw new NumberFormatException();
            return port;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException(invalidMessage);
        }
    }

    public static InetAddress bindAddress(String bind, String invalidMessage) {
        if (bind == null || bind.length() > 255 || bind.chars().anyMatch(ch -> Character.isISOControl(ch) || Character.isWhitespace(ch)))
            throw new IllegalArgumentException(invalidMessage);
        String host = bind;
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) host = host.substring(1, host.length() - 1);
        if (ipv4(host) && !validIpv4(host)) throw new IllegalArgumentException(invalidMessage);
        try {
            return InetAddress.getByName(host);
        } catch (UnknownHostException error) {
            throw new IllegalArgumentException(invalidMessage);
        }
    }

    /**
     * 规范化后的前缀；空白表示未配置。只接受指定 scheme。
     * 非法值直接失败，信息里不回显原文。
     */
    public static String baseUrl(String raw, String scheme) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.trim();
        if (value.length() > 2048) throw new IllegalArgumentException("调用地址前缀无效");
        URI uri;
        try { uri = new URI(value); }
        catch (URISyntaxException error) { throw new IllegalArgumentException("调用地址前缀无效"); }
        String actual = uri.getScheme();
        if (actual == null || !actual.equalsIgnoreCase(scheme))
            throw new IllegalArgumentException("调用地址前缀只允许 " + scheme);
        if (uri.getHost() == null || uri.getHost().isBlank())
            throw new IllegalArgumentException("调用地址前缀必须包含主机名");
        if (uri.getRawUserInfo() != null) throw new IllegalArgumentException("调用地址前缀不能包含用户信息");
        if (uri.getRawQuery() != null) throw new IllegalArgumentException("调用地址前缀不能包含查询参数");
        if (uri.getRawFragment() != null) throw new IllegalArgumentException("调用地址前缀不能包含片段");
        if (uri.getPort() == 0 || uri.getPort() > 65535) throw new IllegalArgumentException("调用地址前缀的端口无效");
        String path = uri.getRawPath();
        if (path != null && !path.isEmpty() && !"/".equals(path))
            throw new IllegalArgumentException("调用地址前缀不能包含路径");
        if (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        return value;
    }

    private static boolean ipv4(String host) {
        return host.indexOf(':') < 0 && host.indexOf('.') >= 0 && host.chars().allMatch(ch -> ch == '.' || Character.isDigit(ch));
    }

    private static boolean validIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return false;
            try {
                int value = Integer.parseInt(part);
                if (value < 0 || value > 255) return false;
            } catch (NumberFormatException error) {
                return false;
            }
        }
        return true;
    }
}
