package com.lingye.server.bootstrap;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 解析 LINGYE_DATA。禁止默认写死机器绝对路径；未设置则失败。
 * 启动脚本应导出相对仓库的 data/。
 */
public final class DataDirectory {
    public static final String ENV = "LINGYE_DATA";

    private DataDirectory() {}

    public static Path requireFromEnv() {
        String raw = System.getenv(ENV);
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException(
                    "必须设置环境变量 " + ENV + "（指向数据目录，例如仓库下的 data/）。不再提供写死的绝对路径默认值。");
        }
        Path dir = Path.of(raw).toAbsolutePath().normalize();
        try {
            Files.createDirectories(dir);
        } catch (Exception e) {
            throw new IllegalStateException("无法创建或访问 " + ENV + "=" + dir + ": " + e.getMessage(), e);
        }
        return dir;
    }

    public static Path resolve(String configured) {
        if (configured == null || configured.isBlank()) {
            return requireFromEnv();
        }
        Path dir = Path.of(configured).toAbsolutePath().normalize();
        try {
            Files.createDirectories(dir);
        } catch (Exception e) {
            throw new IllegalStateException("无法创建或访问数据目录 " + dir + ": " + e.getMessage(), e);
        }
        return dir;
    }
}
