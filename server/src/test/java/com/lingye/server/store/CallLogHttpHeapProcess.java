package com.lingye.server.store;

import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.contract.ContractServer;
import com.lingye.server.contract.Platform;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import tools.jackson.databind.ObjectMapper;

/** Child HTTP server with a heap smaller than the complete requested log page. */
public final class CallLogHttpHeapProcess {
    public static void main(String[] args) throws Exception {
        Path data = Path.of(args[1]); int pgPort = Integer.parseInt(args[2]);
        var json = new ObjectMapper();
        try (var platform = Platform.open(data)) {
            var source = json.valueToTree(Map.of("name", "stream-probe", "host", "127.0.0.1", "port", pgPort,
                    "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
            if (!Boolean.TRUE.equals(platform.testConnection(source).get("ok"))) throw new AssertionError("synthetic PG probe failed");
            String ds = (String) platform.createSource(source).get("id");
            String app = (String) platform.createApp(json.valueToTree(Map.of("name", "stream-probe", "code", "stream_probe"))).get("id");
            String ep = (String) platform.createEndpoint(app, json.valueToTree(Map.of("name", "probe", "method", "POST",
                    "path", "/log-stream-probe", "pathMode", "custom", "datasourceId", ds,
                    "sql", "INSERT INTO log_stream_probe(value) VALUES (1); SELECT count(*) AS n FROM log_stream_probe"))).get("id");
            if (!"passed".equals(platform.testEndpoint(app, ep, json.createObjectNode()).get("outcome"))) throw new AssertionError("synthetic test failed");
            if (!Boolean.TRUE.equals(platform.publish(app, ep).get("ok"))) throw new AssertionError("synthetic publish failed");
        }
        if ("boot".equals(args[0])) {
            try (var boot = SpringApplication.run(LingyeApplication.class, "--server.port=0", "--server.address=127.0.0.1",
                    "--spring.main.banner-mode=off", "--lingye.data=" + data.toAbsolutePath(),
                    "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + pgPort + "/postgres",
                    "--spring.datasource.username=lingye", "--spring.datasource.password=fixture-password", "--spring.flyway.enabled=false")) {
                awaitStop(data, ((WebServerApplicationContext) boot).getWebServer().getPort());
            }
        } else {
            try (var platform = Platform.open(data); var server = new ContractServer(platform)) { awaitStop(data, server.start(0)); }
        }
    }

    private static void awaitStop(Path data, int port) throws Exception {
        Files.writeString(data.resolve("http-port"), Integer.toString(port));
        long deadline = System.nanoTime() + Duration.ofSeconds(100).toNanos();
        while (!Files.exists(data.resolve("http-stop"))) {
            if (System.nanoTime() > deadline) throw new AssertionError("parent did not stop its child HTTP fixture");
            Thread.sleep(20);
        }
    }
}
