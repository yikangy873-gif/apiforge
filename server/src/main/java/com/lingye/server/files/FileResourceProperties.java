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

    Path resolveStorage(Path dataDirectory) {
        if (storage != null && !storage.isBlank()) return Path.of(storage).toAbsolutePath().normalize();
        if (dataDirectory == null) throw new IllegalArgumentException("文件存储目录未配置");
        return dataDirectory.resolve("files").toAbsolutePath().normalize();
    }

    void validate() {
        if (maxBytes < 1 || maxBytes > Long.MAX_VALUE - 1024 * 1024)
            throw new IllegalArgumentException("文件大小限制必须为可用的正整数字节数");
    }
}
