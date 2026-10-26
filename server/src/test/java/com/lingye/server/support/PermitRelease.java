package com.lingye.server.support;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.Callable;

/**
 * HTTP 准入名额覆盖到响应写完，客户端可能先读到完整响应、名额随后才归还。
 * 名额上限为 1 时紧随的同通道调用会短暂收到 429；只在 1 秒内重试 429，名额真泄漏时仍持续 429 而失败。
 */
public final class PermitRelease {
    private PermitRelease() {}

    public static HttpResponse<String> afterRelease(Callable<HttpResponse<String>> send) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(1).toNanos();
        while (true) {
            HttpResponse<String> response = send.call();
            if (response.statusCode() != 429 || System.nanoTime() >= end) return response;
            Thread.sleep(10);
        }
    }
}
