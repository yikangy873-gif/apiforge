package com.lingye.server.http;

/** 本机端口、对外 HTTPS 和对外 HTTP 不能占用同一个非零端口。0 只表示测试用的临时端口。 */
public final class PublicListeners {
    private PublicListeners() {}

    public static void ensureDistinct(int listenPort, HttpsSettings https, PublicHttpSettings http) {
        Integer httpsPort = https != null && https.enabled() ? https.port() : null;
        Integer httpPort = http != null && http.enabled() ? http.port() : null;
        if (conflicts(listenPort, httpsPort)) throw new IllegalArgumentException("对外 HTTPS 端口不能与本机端口相同");
        if (conflicts(listenPort, httpPort)) throw new IllegalArgumentException("对外 HTTP 端口不能与本机端口相同");
        if (httpsPort != null && httpPort != null && conflicts(httpsPort, httpPort))
            throw new IllegalArgumentException("对外 HTTP 端口不能与 HTTPS 端口相同");
    }

    private static boolean conflicts(int left, Integer right) {
        return right != null && left > 0 && right > 0 && left == right;
    }
}
