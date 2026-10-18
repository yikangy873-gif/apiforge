package com.lingye.server.contract;

import com.lingye.server.datasource.PgConnections;
import com.lingye.server.sql.JdbcSqlSession;
import com.lingye.server.sql.ScriptExecutor;
import com.lingye.server.sql.ScriptPolicy;
import com.lingye.server.support.IsolatedPostgres;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;

/** A field larger than the entire JVM heap must fail before it is materialized. */
public final class ResultMemoryHeapAcceptance {
    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory(Path.of("/tmp"), "ly-heap-");
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("heapMaximumBytes", Runtime.getRuntime().maxMemory());
        evidence.put("requestedFieldBytes", 128 * 1024 * 1024);
        require(Runtime.getRuntime().maxMemory() < 128 * 1024 * 1024L, "Run this acceptance with -Xmx96m");
        try (var pg = new IsolatedPostgres(work)) {
            try (var observer = pg.connection(); var statement = observer.createStatement()) {
                statement.execute("CREATE TABLE memory_guard_write(id integer primary key)");
            }
            try (var session = session(pg)) {
                var report = ScriptExecutor.execute(ScriptPolicy.prepare(
                        "INSERT INTO memory_guard_write(id) VALUES (1); SELECT repeat('x', 134217728) AS huge",
                        "POST", null), Map.of(), new ScriptExecutor.Limits(15, 10, 10), session, true);
                require(!report.ok() && !report.committed(), "Oversized result must never commit");
                evidence.put("outcome", report.outcome());
                evidence.put("error", report.error());
                evidence.put("limit", report.limit());
                evidence.put("committed", report.committed());
                evidence.put("rollbackAcknowledged", report.rolledBack());
                evidence.put("attempts", report.attempts());
            }
            try (var observer = pg.connection(); var rows = observer.createStatement().executeQuery("SELECT count(*) FROM memory_guard_write")) {
                require(rows.next() && rows.getInt(1) == 0, "The disconnected transaction must have no visible business write");
                evidence.put("observedBusinessRows", 0);
            }
            try (var session = session(pg)) {
                var report = ScriptExecutor.execute(ScriptPolicy.prepare("SELECT 1 AS n", "GET", null),
                        Map.of(), new ScriptExecutor.Limits(5, 10, 10), session, false);
                require(report.ok(), "The database must remain usable after the guarded failure");
                evidence.put("subsequentQueryPassed", true);
            }
        }
        evidence.put("ownedPostgresStopped", !Files.exists(work.resolve("pg/postmaster.pid")));
        long peak = ManagementFactory.getMemoryPoolMXBeans().stream()
                .filter(pool -> pool.getType() == java.lang.management.MemoryType.HEAP)
                .mapToLong(pool -> pool.getPeakUsage().getUsed()).sum();
        evidence.put("sumOfHeapPoolPeakBytes", peak);
        evidence.put("peakDefinition", "sum of each heap pool peak; peaks need not occur simultaneously");
        String json = new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(evidence);
        if (args.length > 0) Files.writeString(Path.of(args[0]), json);
        System.out.println(json);
    }

    private static JdbcSqlSession session(IsolatedPostgres pg) throws Exception {
        return new JdbcSqlSession(PgConnections.open("127.0.0.1", pg.port, "postgres", "lingye", "fixture-password", Map.of()), "public");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
