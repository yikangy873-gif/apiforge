package com.lingye.server.contract;

import com.lingye.server.support.IsolatedPostgres;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Standalone synthetic benchmark. Compile outside target against the same archived
 * classes/test-classes/dependencies for before/after; this file is not a Maven test.
 * Usage: ResourceConcurrencyBenchmark [--loops=100] [--warmup=20] [--seed=20261018]
 *        [--output=/tmp/before.json] [--label=baseline] [--work-dir=/tmp/fresh-dir]
 * Requires LINGYE_PG_BIN pointing at PostgreSQL binaries. Never uses existing DBs.
 */
public final class ResourceConcurrencyBenchmark {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int FAST_CLIENTS = 8, SLOW_CLIENTS = 16, ROWS = 10_000;
    private static final long SAMPLE_MILLIS = 10;
    private static final String USER = "lingye", PASSWORD = "fixture-password";
    private static final String SLOW_SQL = "SELECT r.id, r.payload FROM fixture_records r CROSS JOIN pg_sleep(0.1) WHERE r.id = 1";
    private static final String FAST_SQL = "SELECT id, payload FROM fixture_records WHERE id = :id";
    private static final String MIXED_SQL = "UPDATE fixture_writes SET hits = hits + 1 WHERE id = 1; SELECT hits FROM fixture_writes WHERE id = 1";

    private ResourceConcurrencyBenchmark() {}

    public static void main(String[] args) throws Exception {
        Map<String, String> options = options(args);
        int loops = positive(options, "loops", 100), warmup = positive(options, "warmup", 20);
        long seed = Long.parseLong(options.getOrDefault("seed", "20261018"));
        Path output = Path.of(options.getOrDefault("output", "/tmp/resource-concurrency.json")).toAbsolutePath();
        Path work = options.containsKey("work-dir") ? Path.of(options.get("work-dir")).toAbsolutePath()
                : Files.createTempDirectory(Path.of("/tmp"), "ly-resource-");
        Files.createDirectories(work);
        require(!Files.exists(work.resolve("pg")), "Work directory must not contain a PostgreSQL cluster: " + work);
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("schemaVersion", "resource-concurrency-benchmark.v1");
        report.put("label", options.getOrDefault("label", "unspecified"));
        report.put("startedAt", Instant.now().toString());
        report.put("workDirectory", work.toString());
        report.put("environment", environment());
        report.put("model", Map.ofEntries(
                Map.entry("http", "HTTP/1.1, one shared JDK HttpClient, synchronous send, one outstanding request per client"),
                Map.entry("concurrency", "closed loop; fast=8, slow=16; no backoff, no application retry"),
                Map.entry("loopsPerClient", loops), Map.entry("warmupPerClient", warmup), Map.entry("seed", seed),
                Map.entry("rowsPerBusinessDatabase", ROWS), Map.entry("payloadBytesPerRow", 64),
                Map.entry("catalog", "Platform.openPostgres; postgres database in the owned temporary cluster"),
                Map.entry("businessDatabases", List.of("resource_fast", "resource_slow")),
                Map.entry("slowSql", SLOW_SQL), Map.entry("fastSql", FAST_SQL), Map.entry("mixedSql", MIXED_SQL),
                Map.entry("sampleIntervalMillis", SAMPLE_MILLIS),
                Map.entry("latencyScope", "HTTP request construction/send/full body consumption; success percentiles include only valid 2xx responses"),
                Map.entry("throughputScope", "successful requests divided by the common measured phase wall time"),
                Map.entry("samplerScope", "this JVM includes server, clients and sampler; sampled peaks are lower bounds between samples"),
                Map.entry("waitingMetric", "sampled waiting threads integrated over monotonic time, in waiter-milliseconds; not connection borrow latency")));
        Map<String, Object> cleanup = new LinkedHashMap<>();
        cleanup.put("completed", false);
        report.put("cleanup", cleanup);
        try {
            try (IsolatedPostgres pg = new IsolatedPostgres(work)) {
                report.put("ownedPostgresPort", pg.port);
                require(pg.port != 16332 && pg.port != 18432, "Unexpected protected PostgreSQL port");
                createDatabases(pg);
                try (Platform platform = Platform.openPostgres(work.resolve("catalog"), jdbc(pg.port, "postgres"), USER, PASSWORD)) {
                    String app = (String) platform.createApp(JSON.valueToTree(Map.of("name", "resource-benchmark", "code", "resourcebench"))).get("id");
                    String fastSource = source(platform, pg.port, "resource_fast");
                    String slowSource = source(platform, pg.port, "resource_slow");
                    publish(platform, app, fastSource, "fast", FAST_SQL, true);
                    publish(platform, app, slowSource, "slow", SLOW_SQL, false);
                    publish(platform, app, fastSource, "mixed", MIXED_SQL, false);
                    require(hits(pg.port) == 0, "Mixed endpoint test must roll back");
                    try (ContractServer server = new ContractServer(platform);
                         HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                                 .connectTimeout(Duration.ofSeconds(5)).build()) {
                        int port = server.start(0);
                        report.put("httpPort", port);
                        report.put("laneLimits", laneLimits());
                        mixedCheck(http, port, 1);
                        report.put("warmup", phase(http, port, warmup, seed ^ 0x5eedL));
                        try (Sampler sampler = new Sampler(platform, fastSource, slowSource)) {
                            sampler.start();
                            report.put("measurement", phase(http, port, loops, seed));
                            sampler.close();
                            report.put("resources", sampler.result());
                        }
                        mixedCheck(http, port, 2);
                        require(hits(pg.port) == 2, "Mixed endpoint must commit exactly once per HTTP invocation");
                        report.put("mixedWriteQuery", Map.of("httpInvocations", 2, "committedCounter", 2,
                                "includedInMeasuredWorkload", false, "testBeforePublishRolledBack", true));
                    }
                }
            }
            cleanup.put("completed", true);
            cleanup.put("ownedPostgresStopped", true);
            cleanup.put("serverAndHttpClientClosed", true);
            cleanup.put("samplerAndClientWorkersStopped", true);
        } catch (Throwable error) {
            report.put("fatalError", error.getClass().getName() + ": " + error.getMessage());
            throw error;
        } finally {
            report.put("finishedAt", Instant.now().toString());
            Files.createDirectories(output.getParent());
            Files.writeString(output, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
            System.out.println("BENCHMARK_JSON=" + output);
        }
    }

    private static Map<String, String> options(String[] args) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String arg : args) {
            require(arg.startsWith("--") && arg.contains("="), "Expected --name=value, got " + arg);
            String[] pair = arg.substring(2).split("=", 2);
            require(List.of("loops", "warmup", "seed", "output", "label", "work-dir").contains(pair[0]), "Unknown option " + pair[0]);
            out.put(pair[0], pair[1]);
        }
        return out;
    }

    private static int positive(Map<String, String> options, String name, int fallback) {
        int value = Integer.parseInt(options.getOrDefault(name, Integer.toString(fallback)));
        require(value > 0, name + " must be positive");
        return value;
    }

    private static String jdbc(int port, String database) {
        return "jdbc:postgresql://127.0.0.1:" + port + "/" + database;
    }

    private static void createDatabases(IsolatedPostgres pg) throws Exception {
        try (Connection connection = pg.connection(); var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE resource_fast");
            statement.execute("CREATE DATABASE resource_slow");
        }
        for (String database : List.of("resource_fast", "resource_slow")) {
            try (Connection connection = DriverManager.getConnection(jdbc(pg.port, database), USER, PASSWORD);
                 var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE fixture_records (id integer PRIMARY KEY, payload text NOT NULL)");
                statement.execute("INSERT INTO fixture_records SELECT i, repeat(md5(i::text), 2) FROM generate_series(1, 10000) i");
                statement.execute("CREATE TABLE fixture_writes (id integer PRIMARY KEY, hits bigint NOT NULL)");
                statement.execute("INSERT INTO fixture_writes VALUES (1, 0)");
                statement.execute("ANALYZE fixture_records");
                try (var rows = statement.executeQuery("SELECT count(*), min(octet_length(payload)), max(octet_length(payload)) FROM fixture_records")) {
                    require(rows.next() && rows.getInt(1) == ROWS && rows.getInt(2) == 64 && rows.getInt(3) == 64, "Synthetic data mismatch");
                }
            }
        }
    }

    private static String source(Platform platform, int port, String database) {
        var body = JSON.valueToTree(Map.of("name", database, "dbType", "postgresql", "host", "127.0.0.1",
                "port", port, "database", database, "schema", "public", "username", USER, "password", PASSWORD));
        require(Boolean.TRUE.equals(platform.testConnection(body).get("ok")), "Source connection failed");
        return (String) platform.createSource(body).get("id");
    }

    private static void publish(Platform platform, String app, String source, String name, String sql, boolean parameter) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("name", name); config.put("path", "/" + name); config.put("method", "POST");
        config.put("datasourceId", source); config.put("sql", sql); config.put("timeoutSec", 30);
        config.put("maxReturnRows", 10); config.put("maxAffectedRows", 10);
        config.put("params", parameter ? List.of(Map.of("sourceKey", "id", "name", "id", "type", "integer", "required", true)) : List.of());
        String endpoint = (String) platform.createEndpoint(app, JSON.valueToTree(config)).get("id");
        var test = platform.testEndpoint(app, endpoint, JSON.valueToTree(Map.of("payload", Map.of("id", 1))));
        require("passed".equals(test.get("outcome")), "Endpoint test failed: " + test);
        require(Boolean.TRUE.equals(platform.publish(app, endpoint).get("ok")), "Publish failed");
    }

    private static long hits(int port) throws Exception {
        try (Connection connection = DriverManager.getConnection(jdbc(port, "resource_fast"), USER, PASSWORD);
             var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT hits FROM fixture_writes WHERE id = 1")) {
            require(rows.next(), "Missing mixed counter"); return rows.getLong(1);
        }
    }

    private static void mixedCheck(HttpClient http, int port, int expected) throws Exception {
        var response = http.send(request(port, "mixed", 1, "mixed-" + expected), HttpResponse.BodyHandlers.ofString());
        require(response.statusCode() == 200, "Mixed HTTP status: " + response.statusCode() + " " + response.body());
        JsonNode row = JSON.readTree(response.body()).path("rows").get(0);
        require(row != null && row.path("hits").asLong() == expected, "Mixed response mismatch: " + response.body());
    }

    private static HttpRequest request(int port, String cohort, int id, String requestId) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/open/resourcebench/" + cohort))
                .timeout(Duration.ofSeconds(45)).header("Content-Type", "application/json").header("X-Request-Id", requestId)
                .POST(HttpRequest.BodyPublishers.ofString("{\"id\":" + id + "}")).build();
    }

    private static Map<String, Object> phase(HttpClient http, int port, int loops, long seed) throws Exception {
        CountDownLatch ready = new CountDownLatch(FAST_CLIENTS + SLOW_CLIENTS), go = new CountDownLatch(1);
        List<Future<List<Observation>>> tasks = new ArrayList<>();
        long started;
        List<Observation> all = new ArrayList<>();
        try (var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int index = 0; index < FAST_CLIENTS + SLOW_CLIENTS; index++) {
                int client = index;
                tasks.add(clients.submit(() -> {
                    String cohort = client < FAST_CLIENTS ? "fast" : "slow";
                    SplittableRandom random = new SplittableRandom(seed + client);
                    List<Observation> observations = new ArrayList<>(loops);
                    ready.countDown(); go.await();
                    for (int i = 0; i < loops; i++) {
                        int id = random.nextInt(1, ROWS + 1);
                        long start = System.nanoTime();
                        int status = 0; boolean valid = false; String category = "", detail = "";
                        try {
                            var response = http.send(request(port, cohort, id, "bench-" + seed + "-" + client + "-" + i), HttpResponse.BodyHandlers.ofString());
                            status = response.statusCode();
                            if (status >= 200 && status < 300) {
                                JsonNode row = JSON.readTree(response.body()).path("rows").get(0);
                                valid = row != null && row.path("id").asInt() == (cohort.equals("slow") ? 1 : id)
                                        && row.path("payload").asString().length() == 64;
                                if (!valid) { category = "invalid_success_body"; detail = response.body(); }
                            } else {
                                category = status == 429 ? "http_429_rejected" : "http_" + status;
                                try { detail = JSON.readTree(response.body()).path("code").asString(); }
                                catch (RuntimeException ignored) { detail = "non_json_error_body"; }
                            }
                        } catch (Exception failure) {
                            category = "exception:" + failure.getClass().getSimpleName();
                            detail = failure.getMessage() == null ? "" : failure.getMessage();
                            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                        }
                        observations.add(new Observation(cohort, start, System.nanoTime(), status, valid, category, truncate(detail)));
                    }
                    return observations;
                }));
            }
            require(ready.await(10, TimeUnit.SECONDS), "Client barrier did not become ready");
            started = System.nanoTime(); go.countDown();
            for (Future<List<Observation>> task : tasks) all.addAll(task.get(loops * 45L + 30, TimeUnit.SECONDS));
        } finally { go.countDown(); }
        long ended = System.nanoTime();
        double wallSeconds = (ended - started) / 1_000_000_000.0;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("wallSeconds", wallSeconds);
        result.put("total", summarize(all, wallSeconds));
        for (String cohort : List.of("fast", "slow"))
            result.put(cohort, summarize(all.stream().filter(o -> o.cohort.equals(cohort)).toList(), wallSeconds));
        System.out.println("PHASE loops=" + loops + " seconds=" + wallSeconds + " results=" + JSON.writeValueAsString(result));
        return result;
    }

    private record Observation(String cohort, long started, long ended, int status, boolean success, String category, String detail) {}

    private static Map<String, Object> summarize(List<Observation> observations, double wallSeconds) {
        List<Double> latencies = observations.stream().filter(Observation::success)
                .map(o -> (o.ended - o.started) / 1_000_000.0).sorted().toList();
        long rejected = observations.stream().filter(o -> o.status == 429).count();
        Map<String, Integer> categories = new TreeMap<>(), statuses = new TreeMap<>();
        Map<String, String> errorExamples = new TreeMap<>();
        for (Observation observation : observations) {
            statuses.merge(Integer.toString(observation.status), 1, Integer::sum);
            if (!observation.success) {
                categories.merge(observation.category, 1, Integer::sum);
                errorExamples.putIfAbsent(observation.category, observation.detail);
            }
        }
        double count = observations.size();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requests", observations.size()); out.put("successes", latencies.size());
        out.put("successfulRequestsPerSecond", latencies.size() / wallSeconds);
        out.put("attemptedRequestsPerSecond", count / wallSeconds);
        out.put("errorRateIncluding429", (count - latencies.size()) / count);
        out.put("rejected429", rejected); out.put("rejected429Rate", rejected / count);
        out.put("otherErrors", observations.size() - latencies.size() - rejected);
        out.put("otherErrorRate", (count - latencies.size() - rejected) / count);
        out.put("successfulLatencyMillis", Map.of("p50", percentile(latencies, .50), "p95", percentile(latencies, .95), "p99", percentile(latencies, .99)));
        out.put("httpStatusCounts", statuses); out.put("errorCategories", categories); out.put("errorExamples", errorExamples);
        return out;
    }

    private static Object percentile(List<Double> sorted, double fraction) {
        return sorted.isEmpty() ? "unavailable_no_successes" : sorted.get(Math.max(0, (int) Math.ceil(sorted.size() * fraction) - 1));
    }

    private static final class Sampler implements AutoCloseable {
        final Platform platform;
        final Map<String, String> sourceNames;
        final Map<String, PoolPeak> pools = new LinkedHashMap<>();
        final Map<String, long[]> gcBefore = gc();
        final java.util.concurrent.ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "resource-benchmark-sampler"));
        long heapPeak, previousNanos, samples, activePeak, totalPeak, waitingPeak;
        double waitingPersonMillis;
        volatile Throwable failure;
        boolean stopped;

        Sampler(Platform platform, String fast, String slow) {
            this.platform = platform; sourceNames = Map.of(fast, "business_fast", slow, "business_slow");
        }
        void start() { sample(); scheduler.scheduleAtFixedRate(this::sample, SAMPLE_MILLIS, SAMPLE_MILLIS, TimeUnit.MILLISECONDS); }
        synchronized void sample() {
            if (stopped) return;
            try {
                long now = System.nanoTime();
                double elapsedMillis = previousNanos == 0 ? 0 : (now - previousNanos) / 1_000_000.0;
                previousNanos = now; samples++;
                heapPeak = Math.max(heapPeak, ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
                Map<String, HikariDataSource> current = discover();
                int active = 0, total = 0, waiting = 0;
                for (var entry : current.entrySet()) {
                    HikariDataSource ds = entry.getValue();
                    var bean = ds.getHikariPoolMXBean();
                    if (bean == null) continue;
                    int a = bean.getActiveConnections(), t = bean.getTotalConnections(), w = bean.getThreadsAwaitingConnection();
                    active += a; total += t; waiting += w;
                    pools.computeIfAbsent(entry.getKey(), ignored -> new PoolPeak()).record(a, t, w, ds.getMaximumPoolSize(), elapsedMillis);
                }
                activePeak = Math.max(activePeak, active); totalPeak = Math.max(totalPeak, total); waitingPeak = Math.max(waitingPeak, waiting);
                waitingPersonMillis += waiting * elapsedMillis;
            } catch (Throwable error) { failure = error; }
        }
        @SuppressWarnings("unchecked")
        Map<String, HikariDataSource> discover() throws Exception {
            Map<String, HikariDataSource> result = new LinkedHashMap<>();
            Object registry = field(platform, "pools");
            Map<String, ?> business = (Map<String, ?>) field(registry, "pools");
            for (var entry : business.entrySet()) {
                String source = entry.getKey().split("@", 2)[0];
                String label = sourceNames.getOrDefault(source, "business_other") + "@" + entry.getKey().split("@", 2)[1];
                Object pool = entry.getValue();
                if (!(pool instanceof com.lingye.server.datasource.BusinessDataSourcePool)) pool = field(pool, "pool");
                result.put(label, (HikariDataSource) field(pool, "ds"));
            }
            Object repository = field(platform, "repository");
            result.put("catalog_read", (HikariDataSource) field(repository, "readers"));
            result.put("catalog_write", (HikariDataSource) field(repository, "writers"));
            return result;
        }
        @Override public void close() throws InterruptedException {
            synchronized (this) { if (stopped) return; sample(); stopped = true; }
            scheduler.shutdownNow(); require(scheduler.awaitTermination(5, TimeUnit.SECONDS), "Sampler failed to stop");
        }
        synchronized Map<String, Object> result() {
            require(stopped, "Stop sampler before reading metrics");
            if (failure != null) throw new IllegalStateException("Pool sampler failed", failure);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("samples", samples); result.put("sampleIntervalMillis", SAMPLE_MILLIS); result.put("sampledHeapUsedPeakBytes", heapPeak);
            result.put("connectionTotals", Map.of("sampledActivePeak", activePeak, "sampledTotalPeak", totalPeak,
                    "sampledWaitingPeak", waitingPeak, "waitingPersonMillis", waitingPersonMillis));
            Map<String, Object> details = new LinkedHashMap<>(); pools.forEach((key, value) -> details.put(key, value.result()));
            result.put("pools", details); result.put("gcDelta", gcDelta(gcBefore, gc()));
            result.put("waitingPersonMillisDefinition", "right-endpoint rectangular integration of sampled Hikari threadsAwaitingConnection; aggregate includes catalog and business pools; not borrow duration or average latency");
            result.put("poolMetricSource", "reflect HikariDataSource and its MXBean directly; do not interpret the historical PoolStats.max field as total connections");
            return result;
        }
    }

    private static final class PoolPeak {
        int active, total, waiting, configuredMaximum;
        double waitingPersonMillis;
        void record(int a, int t, int w, int max, double elapsed) {
            active = Math.max(active, a); total = Math.max(total, t); waiting = Math.max(waiting, w);
            configuredMaximum = Math.max(configuredMaximum, max); waitingPersonMillis += w * elapsed;
        }
        Map<String, Object> result() { return Map.of("sampledActivePeak", active, "sampledTotalPeak", total,
                "sampledWaitingPeak", waiting, "configuredMaximum", configuredMaximum, "waitingPersonMillis", waitingPersonMillis); }
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(target);
    }

    private static Map<String, long[]> gc() {
        Map<String, long[]> result = new LinkedHashMap<>();
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans())
            result.put(bean.getName(), new long[]{bean.getCollectionCount(), bean.getCollectionTime()});
        return result;
    }

    private static Map<String, Object> gcDelta(Map<String, long[]> before, Map<String, long[]> after) {
        Map<String, Object> result = new LinkedHashMap<>(); long count = 0, millis = 0;
        for (var entry : after.entrySet()) {
            long[] previous = before.getOrDefault(entry.getKey(), new long[]{0, 0}), current = entry.getValue();
            long c = Math.max(0, current[0] - previous[0]), m = Math.max(0, current[1] - previous[1]);
            count += c; millis += m; result.put(entry.getKey(), Map.of("collections", c, "collectionMillis", m));
        }
        result.put("totalCollections", count); result.put("totalCollectionMillis", millis); return result;
    }

    private static Map<String, Object> environment() throws Exception {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("javaVersion", System.getProperty("java.version")); result.put("javaVendor", System.getProperty("java.vendor"));
        result.put("javaHome", System.getProperty("java.home")); result.put("vm", System.getProperty("java.vm.name"));
        result.put("jvmArguments", ManagementFactory.getRuntimeMXBean().getInputArguments());
        result.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " " + System.getProperty("os.arch"));
        result.put("availableProcessors", Runtime.getRuntime().availableProcessors()); result.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean bean)
            result.put("physicalMemoryBytes", bean.getTotalMemorySize());
        if (System.getProperty("os.name").equals("Mac OS X")) {
            Process process = new ProcessBuilder("/usr/sbin/sysctl", "-n", "hw.memsize", "hw.logicalcpu", "machdep.cpu.brand_string").redirectErrorStream(true).start();
            String info = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
            require(process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0, "sysctl failed");
            result.put("sysctlMemoryBytesLogicalCpuCpuModel", info.lines().toList());
        }
        return result;
    }

    private static Map<String, Object> laneLimits() {
        var limits = com.lingye.server.http.RequestAdmission.Limits.configured();
        return Map.of("management", limits.management(), "execution", limits.execution(), "published", limits.published(),
                "metadata", limits.metadata(), "drainTimeoutMillis", limits.drainTimeout().toMillis());
    }

    private static String truncate(String text) { return text.length() <= 300 ? text : text.substring(0, 300); }
    private static void require(boolean condition, String message) { if (!condition) throw new IllegalStateException(message); }
}
