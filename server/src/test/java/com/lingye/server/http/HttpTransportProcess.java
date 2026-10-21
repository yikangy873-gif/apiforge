package com.lingye.server.http;

import com.lingye.server.support.TestServer;
import com.lingye.server.contract.Platform;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/** 独立 JVM：传输上限通过 -Dlingye.http.* 系统属性注入，避免影响同一测试进程中的其它服务。 */
public final class HttpTransportProcess {
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        try (var server = new TestServer(Platform.open(dir.resolve("data")),
                new RequestAdmission.Limits(1, 1, 1, 1, Duration.ofMillis(50)))) {
            Files.writeString(dir.resolve("port"), Integer.toString(server.start(0)));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (!Files.exists(dir.resolve("stop")) && System.nanoTime() < deadline) Thread.sleep(20);
        }
    }
}
