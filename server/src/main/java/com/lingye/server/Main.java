package com.lingye.server;

import com.lingye.server.contract.ContractServer;
import com.lingye.server.contract.Platform;
import com.lingye.server.bootstrap.DataDirectory;
import com.lingye.server.files.FileResourceProperties;
import com.lingye.server.http.HttpsSettings;
import com.lingye.server.http.PublicHttpSettings;
import com.lingye.server.http.RequestAdmission;
import com.lingye.server.sqlagent.SqlAgentSettings;
import java.nio.file.Path;

/**
 * 旧契约入口（JDK HttpServer）。与 Boot 入口双轨并存。
 * 必须设置 LINGYE_DATA（无默认绝对路径）；端口 LINGYE_PORT，默认 18080。
 */
public final class Main {
    private Main() {}

    public static void main(String[] args) throws Exception {
        HttpsSettings https = HttpsSettings.configured();
        PublicHttpSettings publicHttp = PublicHttpSettings.configured();
        Path dir = DataDirectory.requireFromEnv();
        int port = Integer.parseInt(System.getenv().getOrDefault("LINGYE_PORT", "18080"));
        ContractServer server = new ContractServer(Platform.open(dir), RequestAdmission.Limits.configured(),
                SqlAgentSettings.configured(), FileResourceProperties.configured(), https, publicHttp);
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
        if (https.enabled()) System.out.println("lingye-server (legacy Main) " + server.httpsUrl());
        if (publicHttp.enabled()) System.out.println("lingye-server (legacy Main) " + server.publicHttpUrl());
        System.out.println("LINGYE_DATA=" + dir.toAbsolutePath().normalize());
    }
}
