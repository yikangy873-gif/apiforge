package com.lingye.server.contract;

import com.lingye.server.http.EndpointTransport;
import com.lingye.server.http.HttpsSettings;
import com.lingye.server.http.PublicHttpSettings;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;

/**
 * 接口调用地址：本机端口、对外 HTTPS/HTTP 端口及其前缀配置，按发布协议生成 callUrl / callUrls。
 * 由 Platform 及其每次请求的视图共享同一实例；端口在 Web 服务绑定后写入，读取时取实际值。
 */
final class CallAddresses {
    private volatile int listenPort = 18080;
    private volatile String httpsBaseUrl;
    private volatile boolean httpsEnabled;
    private volatile IntSupplier httpsPort = () -> -1;
    private volatile String httpBaseUrl;
    private volatile boolean httpEnabled;
    private volatile IntSupplier httpPort = () -> -1;

    void listenPort(int port) { this.listenPort = port; }

    /** 发布后展示的 HTTPS 调用地址前缀。空白恢复为端口回退规则。 */
    void httpsBaseUrl(String baseUrl) { this.httpsBaseUrl = baseUrl == null || baseUrl.isBlank() ? null : baseUrl; }

    void configure(HttpsSettings https, PublicHttpSettings http, IntSupplier httpsPort, IntSupplier httpPort) {
        this.httpsBaseUrl = https == null ? null : https.publicBaseUrl();
        this.httpsEnabled = https != null && https.enabled();
        this.httpsPort = httpsPort == null ? () -> -1 : httpsPort;
        this.httpEnabled = http != null && http.enabled();
        this.httpBaseUrl = httpEnabled ? http.publicBaseUrl() : null;
        this.httpPort = httpPort == null ? () -> -1 : httpPort;
    }

    /**
     * 按发布协议列出 “METHOD URL”：https/both 先给 HTTPS 地址，both 再追加不同的 HTTP 地址；http 只给 HTTP 地址。
     * 某协议未配置前缀时，端口启用则用 127.0.0.1:实际端口，否则回退本机地址。
     */
    List<String> addresses(String method, String requestPath, String transport) {
        String stored = EndpointTransport.stored(transport);
        String https = base(true) + requestPath;
        String http = base(false) + requestPath;
        List<String> urls = new ArrayList<>();
        if (EndpointTransport.HTTP.equals(stored)) urls.add(method + " " + http);
        else {
            urls.add(method + " " + https);
            if (EndpointTransport.BOTH.equals(stored) && !https.equals(http)) urls.add(method + " " + http);
        }
        return urls;
    }

    /** 管理接口看到的对外协议。未启用且未配置前缀时 baseUrl 为 null，不回落到本机地址。 */
    Map<String, Object> publicTransport() {
        Map<String, Object> https = new LinkedHashMap<>();
        https.put("enabled", httpsEnabled);
        https.put("port", advertisedPort(httpsEnabled, httpsPort));
        https.put("baseUrl", advertisedBase(true));
        Map<String, Object> http = new LinkedHashMap<>();
        http.put("enabled", httpEnabled);
        http.put("port", advertisedPort(httpEnabled, httpPort));
        http.put("baseUrl", advertisedBase(false));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("https", https);
        body.put("http", http);
        return body;
    }

    private String base(boolean https) {
        if (https) {
            if (httpsBaseUrl != null && !httpsBaseUrl.isBlank()) return httpsBaseUrl;
            if (httpsEnabled) return "https://127.0.0.1:" + positivePort(httpsPort);
            return localBase();
        }
        if (httpEnabled) {
            if (httpBaseUrl != null && !httpBaseUrl.isBlank()) return httpBaseUrl;
            return "http://127.0.0.1:" + positivePort(httpPort);
        }
        return localBase();
    }

    private String advertisedBase(boolean https) {
        if (https) {
            if (httpsBaseUrl != null && !httpsBaseUrl.isBlank()) return httpsBaseUrl;
            if (!httpsEnabled) return null;
            Integer port = advertisedPort(true, httpsPort);
            return port == null ? null : "https://127.0.0.1:" + port;
        }
        if (!httpEnabled) return null;
        if (httpBaseUrl != null && !httpBaseUrl.isBlank()) return httpBaseUrl;
        Integer port = advertisedPort(true, httpPort);
        return port == null ? null : "http://127.0.0.1:" + port;
    }

    private static Integer advertisedPort(boolean enabled, IntSupplier supplier) {
        if (!enabled) return null;
        try {
            int port = supplier == null ? -1 : supplier.getAsInt();
            return port > 0 ? port : null;
        } catch (RuntimeException error) {
            return null;
        }
    }

    private int positivePort(IntSupplier supplier) {
        Integer port = advertisedPort(true, supplier);
        return port == null ? listenPort : port;
    }

    private String localBase() { return "http://127.0.0.1:" + listenPort; }
}
