package com.lingye.server.support;

import java.nio.file.Files;
import java.nio.file.Path;

/** 测试用路径：优先环境变量，避免写死 /home/box/... */
public final class TestPaths {
    private TestPaths() {}

    public static Path pgBin() {
        String env = System.getenv("LINGYE_PG_BIN");
        if (env != null && !env.isBlank()) {
            return Path.of(env);
        }
        Path def = Path.of("/usr/lib/postgresql/16/bin");
        if (Files.isDirectory(def)) {
            return def;
        }
        // 常见 Homebrew / 自定义布局可再扩；找不到则返回默认供断言给出明确失败
        return def;
    }
}
