import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 调用日志第 4 批压测发起器：按固定到达速率（开环，不因服务变慢而少发）调用已发布接口，
 * 每秒记录状态码、延迟分位与日志写库状态（unshippedBytes、lagMillis、shippedCount 等）。
 * 单文件、无依赖，用 JDK 21 直接运行：
 *   java CallLogLoad.java --url=http://127.0.0.1:28081/api/open/bench/staff \
 *        --status=http://127.0.0.1:28081/api/admin/call-logs --phases=600x600,2000x600 --run=burst --out=dir
 * phases 为“每秒请求数x秒数”，逗号分隔依次执行。每次运行的请求带 User-Agent “calllog-b4/<run>”，
 * 事后可按 user_agent 在日志库里核对条数。
 * --body=echo（默认）发约 1.2 KB 的回显请求；--body=phone 只发 {"phone":"138xxxxxxxx"}，号码在 --phones 个之内随机，
 * 另有约 5% 落在范围外（查无此人），用于 SQL 接口压测。
 */
public final class CallLogLoad {
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));
    private static final Pattern NUMBER = Pattern.compile("\"(unshippedBytes|lagMillis|shippedCount|droppedCount|failureCount|segments|skippedRows)\":(-?\\d+)");
    private static final Pattern READY = Pattern.compile("\"ready\":(true|false)");
    private static final Pattern LAST_ERROR = Pattern.compile("\"lastError\":(null|\"[^\"]*\")");

    record Phase(int rate, int seconds) {}
    record Result(long sentNanos, int status, long latencyMicros) {}

    public static void main(String[] args) throws Exception {
        Map<String, String> options = new LinkedHashMap<>();
        for (String arg : args) {
            int eq = arg.indexOf('=');
            if (!arg.startsWith("--") || eq < 0) throw new IllegalArgumentException("参数格式为 --name=value：" + arg);
            options.put(arg.substring(2, eq), arg.substring(eq + 1));
        }
        URI url = URI.create(required(options, "url"));
        String statusUrl = options.get("status");
        Path spoolDir = options.containsKey("spool") ? Path.of(options.get("spool")) : null;
        String run = options.getOrDefault("run", "run-" + System.currentTimeMillis());
        int maxInFlight = Integer.parseInt(options.getOrDefault("max-in-flight", "4000"));
        Path out = Path.of(options.getOrDefault("out", "."));
        boolean phoneBody = "phone".equals(options.getOrDefault("body", "echo"));
        int phones = Integer.parseInt(options.getOrDefault("phones", "1000000"));
        Files.createDirectories(out);
        List<Phase> phases = new ArrayList<>();
        for (String part : required(options, "phases").split(",")) {
            String[] rs = part.trim().split("x");
            phases.add(new Phase(Integer.parseInt(rs[0]), Integer.parseInt(rs[1])));
        }

        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
        ConcurrentLinkedQueue<Result> results = new ConcurrentLinkedQueue<>();
        AtomicInteger inFlight = new AtomicInteger();
        AtomicLong skipped = new AtomicLong();
        String userAgent = "calllog-b4/" + run;
        long start = System.nanoTime();
        Instant startedAt = Instant.now();
        int totalSeconds = phases.stream().mapToInt(Phase::seconds).sum();

        // 状态采样：每秒一次，写到 status.csv。
        List<String> statusRows = new ArrayList<>();
        Thread sampler = Thread.ofVirtual().start(() -> {
            if (statusUrl == null) return;
            HttpRequest probe = HttpRequest.newBuilder(URI.create(statusUrl + "?limit=1&startTime=2000-01-01T00:00:00%2B08:00&endTime=2000-01-01T00:00:01%2B08:00"))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            while (!Thread.currentThread().isInterrupted()) {
                long at = System.nanoTime();
                String row;
                try {
                    String body = client.send(probe, HttpResponse.BodyHandlers.ofString()).body();
                    Map<String, String> values = new TreeMap<>();
                    Matcher m = NUMBER.matcher(body);
                    while (m.find()) values.putIfAbsent(m.group(1), m.group(2));
                    Matcher ready = READY.matcher(body);
                    Matcher error = LAST_ERROR.matcher(body);
                    row = String.join(",", fmt(at - start), CLOCK.format(Instant.now()), values.getOrDefault("unshippedBytes", ""),
                            values.getOrDefault("lagMillis", ""), values.getOrDefault("shippedCount", ""), values.getOrDefault("droppedCount", ""),
                            values.getOrDefault("failureCount", ""), values.getOrDefault("segments", ""), ready.find() ? ready.group(1) : "",
                            error.find() ? error.group(1).replace(',', ' ') : "");
                } catch (Exception failure) {
                    row = fmt(at - start) + "," + CLOCK.format(Instant.now()) + ",,,,,,,,probe-failed " + failure.getClass().getSimpleName();
                }
                row += "," + spoolBytes(spoolDir);
                synchronized (statusRows) { statusRows.add(row); }
                LockSupport.parkNanos(Math.max(0, 1_000_000_000L - (System.nanoTime() - at)));
            }
        });

        // 发送：每个阶段按速率均匀排开，开环。
        long offset = 0;
        for (Phase phase : phases) {
            long interval = 1_000_000_000L / phase.rate();
            long phaseStart = start + offset;
            long count = (long) phase.rate() * phase.seconds();
            for (long i = 0; i < count; i++) {
                long due = phaseStart + i * interval;
                long wait = due - System.nanoTime();
                if (wait > 0) LockSupport.parkNanos(wait);
                if (inFlight.get() >= maxInFlight) { skipped.incrementAndGet(); continue; }
                inFlight.incrementAndGet();
                long sent = System.nanoTime();
                HttpRequest request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(30))
                        .header("content-type", "application/json").header("user-agent", userAgent)
                        .POST(HttpRequest.BodyPublishers.ofString(phoneBody ? phoneBody(phones) : body(i))).build();
                client.sendAsync(request, HttpResponse.BodyHandlers.discarding()).whenComplete((response, failure) -> {
                    inFlight.decrementAndGet();
                    int status = failure != null ? -1 : response.statusCode();
                    results.add(new Result(sent - start, status, (System.nanoTime() - sent) / 1000));
                });
            }
            offset += (long) phase.seconds() * 1_000_000_000L;
        }
        long drainDeadline = System.nanoTime() + Duration.ofSeconds(35).toNanos();
        while (inFlight.get() > 0 && System.nanoTime() < drainDeadline) LockSupport.parkNanos(10_000_000);
        // 发完后继续采样，直到日志全部写库（最多 10 分钟），观察补写。
        long tailDeadline = System.nanoTime() + Duration.ofMinutes(Long.parseLong(options.getOrDefault("tail-minutes", "10"))).toNanos();
        while (System.nanoTime() < tailDeadline) {
            String last;
            synchronized (statusRows) { last = statusRows.isEmpty() ? "" : statusRows.get(statusRows.size() - 1); }
            String[] cols = last.split(",", -1);
            if (statusUrl == null || (cols.length > 3 && "0".equals(cols[2]) && System.nanoTime() - start > (long) totalSeconds * 1_000_000_000L + 3_000_000_000L)) break;
            LockSupport.parkNanos(500_000_000L);
        }
        LockSupport.parkNanos(1_500_000_000L);
        sampler.interrupt();
        sampler.join();

        // 汇总：每秒一行 + 每阶段一行。
        List<Result> all = new ArrayList<>(results);
        int seconds = (int) Math.ceil(all.stream().mapToLong(Result::sentNanos).max().orElse(0) / 1e9) + 1;
        List<List<Result>> bySecond = new ArrayList<>();
        for (int i = 0; i < seconds; i++) bySecond.add(new ArrayList<>());
        for (Result result : all) bySecond.get((int) (result.sentNanos() / 1_000_000_000L)).add(result);
        try (PrintWriter csv = new PrintWriter(Files.newBufferedWriter(out.resolve(run + "-requests.csv")))) {
            csv.println("second,sent,ok200,busy429,other,errors,p50ms,p95ms,p99ms,maxms");
            for (int i = 0; i < seconds; i++) csv.println(i + "," + line(bySecond.get(i)));
        }
        try (PrintWriter csv = new PrintWriter(Files.newBufferedWriter(out.resolve(run + "-status.csv")))) {
            csv.println("second,clock,unshippedBytes,lagMillis,shippedCount,droppedCount,failureCount,segments,ready,lastError,spoolDirBytes");
            synchronized (statusRows) { statusRows.forEach(csv::println); }
        }
        StringBuilder summary = new StringBuilder();
        summary.append("run=").append(run).append(" startedAt=").append(startedAt).append(" userAgent=").append(userAgent).append('\n');
        long phaseOffset = 0;
        for (Phase phase : phases) {
            long from = phaseOffset, to = phaseOffset + (long) phase.seconds() * 1_000_000_000L;
            List<Result> slice = all.stream().filter(r -> r.sentNanos() >= from && r.sentNanos() < to).toList();
            summary.append("phase ").append(phase.rate()).append("/s x ").append(phase.seconds()).append("s: ")
                    .append("second,sent,ok200,busy429,other,errors,p50ms,p95ms,p99ms,maxms = ").append(line(slice)).append('\n');
            phaseOffset = to;
        }
        summary.append("total responses=").append(all.size()).append(" skippedByClient(maxInFlight)=").append(skipped.get()).append('\n');
        Map<Integer, Long> statuses = new TreeMap<>();
        for (Result r : all) statuses.merge(r.status(), 1L, Long::sum);
        summary.append("statuses=").append(statuses).append('\n');
        Files.writeString(out.resolve(run + "-summary.txt"), summary);
        System.out.print(summary);
    }

    private static String line(List<Result> rows) {
        long ok = 0, busy = 0, other = 0, errors = 0;
        long[] latencies = new long[rows.size()];
        int n = 0;
        for (Result r : rows) {
            if (r.status() == 200) ok++;
            else if (r.status() == 429) busy++;
            else if (r.status() < 0) errors++;
            else other++;
            latencies[n++] = r.latencyMicros();
        }
        Arrays.sort(latencies);
        return rows.size() + "," + ok + "," + busy + "," + other + "," + errors + "," + pct(latencies, 0.50) + "," + pct(latencies, 0.95) + ","
                + pct(latencies, 0.99) + "," + (latencies.length == 0 ? "" : String.format("%.1f", latencies[latencies.length - 1] / 1000.0));
    }

    private static String pct(long[] sorted, double p) {
        if (sorted.length == 0) return "";
        return String.format("%.1f", sorted[Math.min(sorted.length - 1, (int) Math.ceil(p * sorted.length) - 1)] / 1000.0);
    }

    /** 本地发送缓冲目录在磁盘上的字节数（日志库停掉时列表接口返回 503，靠它观察缓冲累积与消化）。 */
    private static String spoolBytes(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return "";
        try (var files = Files.list(dir)) {
            return String.valueOf(files.filter(Files::isRegularFile).mapToLong(f -> f.toFile().length()).sum());
        } catch (Exception failure) {
            return "";
        }
    }

    private static String fmt(long nanos) { return String.format("%.1f", nanos / 1e9); }

    /** 请求约 1.2 KB：12 段随机字符，接口逐行回显，响应压缩后约 1.5–2 KB，与方案估算一致。 */
    private static String body(long seq) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            if (i > 0) items.append(',');
            items.append('"');
            for (int j = 0; j < 80; j++) items.append(Character.forDigit(random.nextInt(36), 36));
            items.append('"');
        }
        return "{\"seq\":" + seq + ",\"orgId\":\"ORG-" + random.nextInt(1000) + "\",\"phone\":\"138" + String.format("%08d", random.nextInt(100_000_000))
                + "\",\"page\":1,\"size\":20,\"operator\":\"bench-user\",\"items\":[" + items + "]}";
    }

    private static String phoneBody(int phones) {
        int n = 1 + ThreadLocalRandom.current().nextInt(phones + phones / 20);
        return "{\"phone\":\"138" + String.format("%08d", n) + "\"}";
    }

    private static String required(Map<String, String> options, String name) {
        String value = options.get(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少 --" + name);
        return value;
    }

    private CallLogLoad() {}
}
