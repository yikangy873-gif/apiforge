package com.lingye.server.bootstrap;

import com.lingye.server.datasource.SecretBox;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 将演示契约目录中数据源口令解密写入临时文件（供启动脚本读取）。
 * 不向标准输出打印明文。仅用于本机演示 Boot 启动。
 */
public final class MetaPasswordExporter {
    private MetaPasswordExporter() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: MetaPasswordExporter <LINGYE_DATA> <out-file>");
            System.exit(2);
        }
        Path data = Path.of(args[0]);
        Path out = Path.of(args[1]);
        JsonNode root = new ObjectMapper().readTree(Files.readString(data.resolve("contract-catalog.json")));
        JsonNode src = root.path("sources").get(0);
        String cipher = src.path("passwordCipher").asString();
        String password = SecretBox.load(data).decrypt(cipher);
        Files.writeString(out, password);
        try {
            Files.setPosixFilePermissions(out, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException ignored) {
            // non-posix
        }
        System.out.println("meta password exported to file (not printed)");
    }
}
