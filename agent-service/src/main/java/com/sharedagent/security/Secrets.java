package com.sharedagent.security;

public final class Secrets {
    private final javax.crypto.spec.SecretKeySpec key;
    private final java.security.SecureRandom random = new java.security.SecureRandom();
    public Secrets(String encoded) {
        byte[] bytes;
        try { bytes = java.util.Base64.getDecoder().decode(encoded); }
        catch (RuntimeException e) { throw new IllegalArgumentException("主密钥必须是 32 字节的 Base64"); }
        if (bytes.length != 32) throw new IllegalArgumentException("主密钥必须是 32 字节的 Base64");
        key = new javax.crypto.spec.SecretKeySpec(bytes, "AES");
    }
    public String encrypt(String value) {
        try {
            byte[] nonce=new byte[12]; random.nextBytes(nonce);
            var cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,key,new javax.crypto.spec.GCMParameterSpec(128,nonce));
            cipher.updateAAD("shared-agent:model-key:v1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] result=cipher.doFinal(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var bytes=java.nio.ByteBuffer.allocate(12+result.length).put(nonce).put(result).array();
            return "v1."+java.util.Base64.getEncoder().encodeToString(bytes);
        } catch (Exception e) { throw new IllegalStateException("密钥加密失败"); }
    }
    public String decrypt(String value) {
        try {
            if (!value.startsWith("v1.")) throw new IllegalArgumentException();
            byte[] bytes=java.util.Base64.getDecoder().decode(value.substring(3));
            if(bytes.length<28) throw new IllegalArgumentException();
            var cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE,key,new javax.crypto.spec.GCMParameterSpec(128,java.util.Arrays.copyOf(bytes,12)));
            cipher.updateAAD("shared-agent:model-key:v1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return new String(cipher.doFinal(bytes,12,bytes.length-12),java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) { throw new IllegalStateException("密钥无法解密，请核对部署主密钥"); }
    }
    public String hash(String value) {
        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException("摘要计算失败"); }
    }
    public static String token() {
        byte[] bytes=new byte[32]; new java.security.SecureRandom().nextBytes(bytes);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
