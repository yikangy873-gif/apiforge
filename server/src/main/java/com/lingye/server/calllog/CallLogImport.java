package com.lingye.server.calllog;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 旧日志迁移（方案第 9 节）：把文件日志 open-calls.jsonl、归档 open-calls-archive/*.jsonl 与早期的 open-calls.json
 * 一次性导入日志库。只导入日志页会显示的正式调用（{@link CallLogRecords#confirmable}），超过保留期的跳过；
 * 按主键 (called_at, id) 去重，可以重复执行。只读文件，不修改、不删除。
 *
 * <p>用法：{@code CallLogImport <数据目录> [--dry-run]}。连接配置与后端相同（LINGYE_CALL_LOG_STORE=postgres、
 * LINGYE_CALL_LOG_DB_* 或 LINGYE_META_*）。
 */
public final class CallLogImport {
    private static final TypeReference<LinkedHashMap<String, Object>> RECORD = new TypeReference<>() {};
    private static final TypeReference<List<LinkedHashMap<String, Object>>> RECORDS = new TypeReference<>() {};
    private static final int BATCH = 500;

    /** 导入结果：read 为读到的记录数（含重复），unreadable 为无法解析的行（不在 read 内），imported 为新写入的条数。 */
    public record Report(int files, long read, long duplicates, long notFormal, long expired, long unreadable, long rejected, long imported,
                         boolean dryRun) {
        String describe() {
            return "文件 " + files + " 个，读到记录 " + read + " 条（另有无法解析的行 " + unreadable + "）：文件间重复 " + duplicates
                    + "，非正式调用（测试或不完整）" + notFormal + "，超过保留期 " + expired + "；"
                    + (dryRun ? "预演未写入，候选 " + imported + " 条（未与日志库比对）"
                              : "新写入 " + imported + " 条，被数据库拒绝 " + rejected + " 条，其余 "
                                + (read - duplicates - notFormal - expired - rejected - imported) + " 条已在日志库中");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 2 || (args.length == 2 && !"--dry-run".equals(args[1]))) {
            System.err.println("用法: CallLogImport <数据目录> [--dry-run]");
            System.exit(2);
        }
        CallLogDatabaseSettings settings = CallLogDatabaseSettings.configured();
        if (settings == null) {
            System.err.println("需设置 LINGYE_CALL_LOG_STORE=postgres 以及日志库连接（LINGYE_CALL_LOG_DB_* 或 LINGYE_META_*）");
            System.exit(2);
        }
        Report report = run(settings, Path.of(args[0]), args.length == 2, Clock.system(settings.zone()));
        System.out.println(report.describe());
    }

    public static Report run(CallLogDatabaseSettings settings, Path dataDirectory, boolean dryRun, Clock clock) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        List<Path> files = sources(dataDirectory);
        LocalDate oldest = LocalDate.now(clock.withZone(settings.zone())).minusDays(settings.retentionDays());
        long[] counts = new long[5]; // read, duplicates, notFormal, expired, unreadable
        Set<String> seen = new HashSet<>();
        List<byte[]> pending = new ArrayList<>();
        long imported = 0;
        long rejected = 0;
        HikariDataSource dataSource = dryRun ? null : pool(settings);
        try {
            CallLogWriter writer = null;
            if (dataSource != null) {
                CallLogDatabase.migrate(dataSource, settings);
                writer = new CallLogWriter(settings, dataSource, new CallLogPartitions(settings, dataSource), mapper, clock);
            }
            for (Path file : files) {
                for (Map<String, Object> record : records(mapper, file, counts)) {
                    counts[0]++;
                    if (!CallLogRecords.confirmable(record)) { counts[2]++; continue; }
                    Object id = record.get("id");
                    Object at = record.get("at");
                    LocalDate day;
                    try { day = OffsetDateTime.parse(String.valueOf(at)).atZoneSameInstant(settings.zone()).toLocalDate(); }
                    catch (RuntimeException noOffset) { counts[2]++; continue; }
                    if (!(id instanceof String text) || text.isBlank()) { counts[2]++; continue; }
                    if (day.isBefore(oldest)) { counts[3]++; continue; }
                    if (!seen.add(text + "@" + at)) { counts[1]++; continue; }
                    if (writer == null) { imported++; continue; }
                    pending.add(mapper.writeValueAsBytes(record));
                    if (pending.size() >= BATCH) { imported += writer.write(pending); pending.clear(); }
                }
            }
            if (writer != null && !pending.isEmpty()) imported += writer.write(pending);
            if (writer != null) rejected = writer.skippedRows.get();
        } finally {
            if (dataSource != null) dataSource.close();
        }
        return new Report(files.size(), counts[0], counts[1], counts[2], counts[3], counts[4], rejected, imported, dryRun);
    }

    /** 导入用的小连接池：不开批量改写，驱动才会报告每条是否新插入。 */
    private static HikariDataSource pool(CallLogDatabaseSettings settings) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(settings.url());
        config.setUsername(settings.user());
        config.setPassword(settings.password());
        config.setPoolName("lingye-call-log-import");
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(10_000);
        config.addDataSourceProperty("ApplicationName", "lingye-call-log-import");
        return new HikariDataSource(config);
    }

    /** 早期数组文件在前，其次是归档（按文件名），最后是当前日志文件。 */
    static List<Path> sources(Path dataDirectory) throws IOException {
        List<Path> files = new ArrayList<>();
        Path legacy = dataDirectory.resolve("open-calls.json");
        if (Files.isRegularFile(legacy)) files.add(legacy);
        Path archive = dataDirectory.resolve("open-calls-archive");
        if (Files.isDirectory(archive)) {
            try (var list = Files.list(archive)) {
                list.filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(".jsonl")).sorted().forEach(files::add);
            }
        }
        Path journal = dataDirectory.resolve("open-calls.jsonl");
        if (Files.isRegularFile(journal)) files.add(journal);
        return files;
    }

    /** 读出一个文件里的日志记录：.jsonl 每行一个 {token, storedAt, record}（首行为格式头），.json 为记录数组。 */
    private static List<Map<String, Object>> records(ObjectMapper mapper, Path file, long[] counts) throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        if (file.getFileName().toString().endsWith(".json")) {
            // 早期数组文件只在首次升级前存在，体积有限，整体读入。
            try { out.addAll(mapper.readValue(file.toFile(), RECORDS)); }
            catch (RuntimeException damaged) { counts[4]++; }
            return out;
        }
        try (BufferedReader lines = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = lines.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    JsonNode node = mapper.readTree(line);
                    if (node.has("format")) continue;
                    JsonNode record = node.path("record");
                    if (!record.isObject()) { counts[4]++; continue; }
                    out.add(mapper.convertValue(record, RECORD));
                } catch (RuntimeException damaged) {
                    // 进程崩溃可能留下半行：跳过并计数。
                    counts[4]++;
                }
            }
        }
        return out;
    }
}
