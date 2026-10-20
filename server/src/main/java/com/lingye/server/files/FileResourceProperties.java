package com.lingye.server.files;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Configuration for the independent file resource store. */
@ConfigurationProperties(prefix = "lingye.files")
public final class FileResourceProperties {
    public static final long DEFAULT_MAX_BYTES = 10L * 1024 * 1024;

    private String storage = "";
    private long maxBytes = DEFAULT_MAX_BYTES;
    private String accessToken = "";
    private long totalBytes = 1024L * 1024 * 1024;
    private long maxCount = 10_000;
    private long minFreeBytes = 256L * 1024 * 1024;
    private long orphanGraceSeconds = 86_400;

    public FileResourceProperties() {}

    public static FileResourceProperties configured() { return from(System.getenv()); }

    public static FileResourceProperties from(java.util.Map<String, String> environment) {
        var properties = new FileResourceProperties();
        properties.setStorage(environment.get("LINGYE_FILE_STORAGE_DIR"));
        properties.setAccessToken(environment.get("LINGYE_FILE_ACCESS_TOKEN"));
        String limit = environment.get("LINGYE_FILE_MAX_BYTES");
        if (limit != null && !limit.isBlank()) {
            try { properties.setMaxBytes(Long.parseLong(limit)); }
            catch (NumberFormatException invalid) { throw new IllegalArgumentException("文件大小限制必须为正整数"); }
        }
        properties.totalBytes = nonnegative(environment, "LINGYE_FILE_TOTAL_BYTES", properties.totalBytes);
        properties.maxCount = nonnegative(environment, "LINGYE_FILE_MAX_COUNT", properties.maxCount);
        properties.minFreeBytes = nonnegative(environment, "LINGYE_FILE_MIN_FREE_BYTES", properties.minFreeBytes);
        properties.orphanGraceSeconds = nonnegative(environment, "LINGYE_FILE_ORPHAN_GRACE_SECONDS", properties.orphanGraceSeconds);
        properties.validate();
        return properties;
    }

    public FileResourceProperties(Path storage, long maxBytes, String accessToken) {
        this.storage = storage == null ? "" : storage.toString();
        this.maxBytes = maxBytes;
        this.accessToken = accessToken == null ? "" : accessToken;
    }

    public String getStorage() { return storage; }
    public void setStorage(String storage) { this.storage = storage == null ? "" : storage; }
    public long getMaxBytes() { return maxBytes; }
    public void setMaxBytes(long maxBytes) { this.maxBytes = maxBytes; }
    public String getAccessToken() { return accessToken; }
    public void setAccessToken(String accessToken) { this.accessToken = accessToken == null ? "" : accessToken; }

    public long getTotalBytes() { return totalBytes; }
    public void setTotalBytes(long value) { totalBytes = value; }
    public long getMaxCount() { return maxCount; }
    public void setMaxCount(long value) { maxCount = value; }
    public long getMinFreeBytes() { return minFreeBytes; }
    public void setMinFreeBytes(long value) { minFreeBytes = value; }
    public long getOrphanGraceSeconds() { return orphanGraceSeconds; }
    public void setOrphanGraceSeconds(long value) { orphanGraceSeconds = value; }

    private static long nonnegative(java.util.Map<String, String> environment, String key, long fallback) {
        String raw = environment.get(key);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            long value = Long.parseLong(raw.trim());
            if (value < 0) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException invalid) { throw new IllegalArgumentException("Invalid file storage capacity: " + key); }
    }

    Path resolveStorage(Path dataDirectory) {
        if (storage != null && !storage.isBlank()) return Path.of(storage).toAbsolutePath().normalize();
        if (dataDirectory == null) throw new IllegalArgumentException("文件存储目录未配置");
        return dataDirectory.resolve("files").toAbsolutePath().normalize();
    }

    void validate() {
        if (totalBytes < 0 || maxCount < 0 || minFreeBytes < 0 || orphanGraceSeconds < 0)
            throw new IllegalArgumentException("文件容量限制必须为非负整数");
        if (maxBytes < 1 || maxBytes > (Long.MAX_VALUE - 2 * 1024 * 1024) / 2)
            throw new IllegalArgumentException("文件大小限制必须为可用的正整数字节数");
    }
}
