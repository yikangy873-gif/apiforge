package com.lingye.server.datasource;

import com.lingye.server.RuleException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.EnumSet;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** AES-GCM。密钥来自环境变量或数据目录，不进仓库、不进日志。 */
public final class SecretBox {
    private final byte[] key;
    private final SecureRandom random = new SecureRandom();

    private SecretBox(byte[] key) { this.key = key; }

    public static SecretBox load(Path dir) {
        try {
            String env = System.getenv("LINGYE_MASTER_KEY");
            if (env != null && !env.isBlank()) {
                byte[] decoded = Base64.getDecoder().decode(env.trim());
                if (decoded.length != 32) throw RuleException.bad("LINGYE_MASTER_KEY 必须是 32 字节的 Base64");
                return new SecretBox(decoded);
            }
            Files.createDirectories(dir);
            Path file = dir.resolve("master.key");
            if (Files.exists(file)) {
                byte[] decoded = Base64.getDecoder().decode(Files.readString(file).trim());
                if (decoded.length != 32) throw RuleException.bad("主密钥文件损坏");
                return new SecretBox(decoded);
            }
            byte[] created = new byte[32];
            new SecureRandom().nextBytes(created);
            Files.writeString(file, Base64.getEncoder().encodeToString(created));
            try {
                Files.setPosixFilePermissions(file, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
                // 非 POSIX 文件系统时仍只把密钥放在数据目录
            }
            return new SecretBox(created);
        } catch (RuleException e) {
            throw e;
        } catch (Exception e) {
            throw RuleException.bad("无法准备密码密钥");
        }
    }

    public String encrypt(String plain) {
        try {
            byte[] iv = new byte[12];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            byte[] body = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] packed = new byte[iv.length + body.length];
            System.arraycopy(iv, 0, packed, 0, iv.length);
            System.arraycopy(body, 0, packed, iv.length, body.length);
            return Base64.getEncoder().encodeToString(packed);
        } catch (Exception e) {
            throw RuleException.bad("密码无法安全保存");
        }
    }

    public String decrypt(String packed) {
        try {
            byte[] all = Base64.getDecoder().decode(packed);
            byte[] iv = new byte[12];
            System.arraycopy(all, 0, iv, 0, 12);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            byte[] plain = cipher.doFinal(all, 12, all.length - 12);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw RuleException.bad("已保存的密码无法读取");
        }
    }
}
