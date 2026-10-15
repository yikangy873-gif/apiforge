package com.lingye.server;

import com.lingye.server.contract.ContractServer;
import com.lingye.server.contract.Platform;
import com.lingye.server.bootstrap.DataDirectory;
import java.nio.file.Path;

/**
 * 旧契约入口（JDK HttpServer）。与 Boot 入口双轨并存。
 * 必须设置 LINGYE_DATA（无默认绝对路径）；端口 LINGYE_PORT，默认 18080。
 */
public final class Main {
    private Main() {}

    public static void main(String[] args) throws Exception {
        Path dir = DataDirectory.requireFromEnv();
        int port = Integer.parseInt(System.getenv().getOrDefault("LINGYE_PORT", "18080"));
        ContractServer server = new ContractServer(Platform.open(dir));
        Thread shutdown = new Thread(server::stop, "lingye-main-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdown);
        int bound;
        try { bound = server.start(port); }
        catch (Exception error) {
            server.stop();
            Runtime.getRuntime().removeShutdownHook(shutdown);
            throw error;
        }
        System.out.println("lingye-server (legacy Main) http://127.0.0.1:" + bound);
        System.out.println("LINGYE_DATA=" + dir.toAbsolutePath().normalize());
    }
}
