package com.lingye.server.sql;

/** One immutable configuration and monotonically charged counters per JDBC request. */
public final class ResultBudget {
    public record Settings(long maxFieldBytes, long maxResultBytes, long maxRequestBytes,
                           long maxResultNodes, long maxRequestNodes, int maxDepth, int fetchSize,
                           long driverMaxResultBufferBytes) {
        public static Settings capture() {
            var settings = new Settings(value("maxFieldBytes", 1_048_576, 1_073_741_824),
                    value("maxResultBytes", 4_194_304, 1_073_741_824), value("maxRequestBytes", 8_388_608, 1_073_741_824),
                    value("maxResultNodes", 100_000, 10_000_000), value("maxRequestNodes", 200_000, 10_000_000),
                    (int) value("maxDepth", 32, 64), (int) value("fetchSize", 16, 1024),
                    value("driverMaxResultBufferBytes", 8_388_608, 1_073_741_824));
            if (settings.maxFieldBytes > settings.maxResultBytes || settings.maxResultBytes > settings.maxRequestBytes
                    || settings.maxResultNodes > settings.maxRequestNodes)
                throw new IllegalArgumentException("结果预算必须满足单字段≤单结果≤单请求，节点预算必须满足单结果≤单请求");
            return settings;
        }
        private static long value(String name, long fallback, long maximum) {
            String raw = System.getProperty("lingye.result." + name);
            long value;
            try { value = raw == null ? fallback : Long.parseLong(raw); }
            catch (NumberFormatException error) { throw new IllegalArgumentException("结果预算配置不合法：" + name); }
            if (value < 1 || value > maximum) throw new IllegalArgumentException("结果预算配置不合法：" + name);
            return value;
        }
    }

    private final Settings settings;
    private long resultBytes, requestBytes, resultNodes, requestNodes;
    private long deadlineNanos;
    private boolean deadlineSet;

    public ResultBudget(Settings settings) { this.settings = settings; }
    public Settings settings() { return settings; }
    public void deadline(long deadline) { deadlineNanos = deadline; deadlineSet = true; }
    public void beginResult() { resultBytes = 0; resultNodes = 0; }

    public void field(long bytes) {
        if (bytes > settings.maxFieldBytes) throw exceeded("单字段字节", "maxFieldBytes");
        charge(bytes + 16, 1);
    }
    public void field(String text) { field(text == null ? 0 : utf8Length(text)); }
    public void node(int depth) { depth(depth); charge(16, 1); }
    public void container(int depth) { depth(depth); charge(32, 1); }
    /** bytea is one SQL element, but its byte[] becomes an additional JSON list of numbers. */
    public void expandedByteArray(int length, int depth) {
        depth(depth + 1);
        charge(32L + 16L * length, 1L + length);
    }
    public void text(String value, int depth) { depth(depth); charge(16 + utf8Length(value), 1); }
    public void depth(int depth) {
        if (depth > settings.maxDepth) throw exceeded("转换嵌套深度", "maxDepth");
    }

    private void charge(long bytes, long nodes) {
        if (bytes > settings.maxResultBytes - resultBytes) throw exceeded("单结果字节", "maxResultBytes");
        if (bytes > settings.maxRequestBytes - requestBytes) throw exceeded("单请求累计读取字节", "maxRequestBytes");
        if (nodes > settings.maxResultNodes - resultNodes) throw exceeded("单结果节点", "maxResultNodes");
        if (nodes > settings.maxRequestNodes - requestNodes) throw exceeded("单请求累计读取节点", "maxRequestNodes");
        resultBytes += bytes; requestBytes += bytes; resultNodes += nodes; requestNodes += nodes;
        if (deadlineSet && (requestNodes & 255) == 0) ExecutionDeadline.remainingMillis(deadlineNanos);
    }

    public static long utf8Length(String value) {
        long bytes = 0;
        for (int index = 0; index < value.length(); index++) {
            char c = value.charAt(index);
            if (c < 128) bytes++;
            else if (c < 2048) bytes += 2;
            else if (Character.isHighSurrogate(c) && index + 1 < value.length()
                    && Character.isLowSurrogate(value.charAt(index + 1))) { bytes += 4; index++; }
            else bytes += Character.isSurrogate(c) ? 1 : 3;
        }
        return bytes;
    }

    private static SqlFault exceeded(String subject, String limit) {
        return new SqlFault(SqlFault.Kind.RESULT_LIMIT, "结果读取超过" + subject + "预算", limit);
    }
}
