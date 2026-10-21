package com.lingye.server.http;

import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Enumeration;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
/** 测试运行时生成证书。调用方负责删除目录，仓库里不留私钥。 */
public final class TestCertificates {
    public static final String PASSWORD_TEXT = "pw-keystore-9f3a";
    public static final char[] PASSWORD = PASSWORD_TEXT.toCharArray();

    private TestCertificates() {}

    public record Material(Path pkcs12, Path certificatePem, Path privateKeyPem, X509Certificate certificate) {}

    public record ClientIdentity(Path caPem, Path pkcs12) {}

    public static Material rsa(Path directory) throws Exception { return generate(directory, "RSA"); }

    public static Material ec(Path directory) throws Exception { return generate(directory, "EC"); }

    public static Material generate(Path directory, String algorithm) throws Exception {
        Files.createDirectories(directory);
        Path pkcs12 = directory.resolve("server.p12");
        List<String> args = new ArrayList<>();
        args.addAll(List.of("-genkeypair", "-alias", "lingye", "-keyalg", algorithm, "-validity", "2",
                "-storetype", "PKCS12", "-keystore", pkcs12.toString(),
                "-storepass", PASSWORD_TEXT, "-keypass", PASSWORD_TEXT,
                "-dname", "CN=lingye-test", "-ext", "san=dns:localhost,ip:127.0.0.1", "-noprompt"));
        if ("EC".equals(algorithm)) args.add("-groupname");
        if ("EC".equals(algorithm)) args.add("secp256r1");
        else { args.add("-keysize"); args.add("2048"); }
        keytool(args);
        return export(directory, pkcs12);
    }

    /** 由 PKCS12 导出的 PKCS#8 再包成 PKCS#1 RSA。 */
    public static Path pkcs1(Path directory, Material material) throws Exception {
        Files.createDirectories(directory);
        PrivateKey key = privateKey(material.pkcs12(), PASSWORD);
        if (!(key instanceof RSAPrivateCrtKey rsa)) throw new IllegalStateException("不是 RSA 私钥");
        Path file = directory.resolve("rsa-pkcs1.pem");
        Files.writeString(file, pem("RSA PRIVATE KEY", pkcs1Der(rsa)));
        return file;
    }

    /** JDK 的 AlgorithmId 认不出 PBES2 名称，加密 PEM 用 openssl 写到临时目录。 */
    public static Path encryptedPkcs8(Path directory, Material material, String password) throws Exception {
        Files.createDirectories(directory);
        Path file = directory.resolve("encrypted.pem");
        Process process = new ProcessBuilder("openssl", "pkcs8", "-topk8", "-v2", "aes-256-cbc",
                "-in", material.privateKeyPem().toString(), "-out", file.toString(), "-passout", "pass:" + password)
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0 || !Files.readString(file).contains("BEGIN ENCRYPTED PRIVATE KEY"))
            throw new IllegalStateException("无法生成加密 PEM");
        if (output.contains(password)) throw new IllegalStateException("加密 PEM 的输出包含口令");
        return file;
    }

    public static Path sec1(Path directory, Material material) throws Exception {
        Files.createDirectories(directory);
        Path file = directory.resolve("ec-sec1.pem");
        Process process = new ProcessBuilder("openssl", "ec", "-in", material.privateKeyPem().toString(), "-out", file.toString())
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0 || !Files.readString(file).contains("BEGIN EC PRIVATE KEY"))
            throw new IllegalStateException("无法生成 EC SEC1 私钥");
        if (output.contains(PASSWORD_TEXT)) throw new IllegalStateException("EC 私钥输出包含口令");
        return file;
    }

    public static ClientIdentity client(Path directory) throws Exception {
        Files.createDirectories(directory);
        Path ca = directory.resolve("ca.p12");
        Path caPem = directory.resolve("ca.pem");
        Path client = directory.resolve("client.p12");
        Path csr = directory.resolve("client.csr");
        Path crt = directory.resolve("client.crt");
        keytool(List.of("-genkeypair", "-alias", "ca", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", ca.toString(), "-storepass", PASSWORD_TEXT, "-keypass", PASSWORD_TEXT,
                "-dname", "CN=lingye-test-ca", "-ext", "bc:c", "-noprompt"));
        keytool(List.of("-exportcert", "-alias", "ca", "-keystore", ca.toString(), "-storepass", PASSWORD_TEXT,
                "-rfc", "-file", caPem.toString()));
        keytool(List.of("-genkeypair", "-alias", "client", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", client.toString(), "-storepass", PASSWORD_TEXT, "-keypass", PASSWORD_TEXT,
                "-dname", "CN=lingye-client", "-noprompt"));
        keytool(List.of("-certreq", "-alias", "client", "-keystore", client.toString(), "-storepass", PASSWORD_TEXT,
                "-file", csr.toString()));
        keytool(List.of("-gencert", "-alias", "ca", "-keystore", ca.toString(), "-storepass", PASSWORD_TEXT,
                "-infile", csr.toString(), "-outfile", crt.toString(), "-rfc", "-validity", "2",
                "-ext", "san=dns:localhost,ip:127.0.0.1", "-ext", "eku=clientAuth"));
        keytool(List.of("-importcert", "-alias", "ca", "-keystore", client.toString(), "-storepass", PASSWORD_TEXT,
                "-file", caPem.toString(), "-noprompt"));
        keytool(List.of("-importcert", "-alias", "client", "-keystore", client.toString(), "-storepass", PASSWORD_TEXT,
                "-file", crt.toString(), "-noprompt"));
        return new ClientIdentity(caPem, client);
    }

    public static SSLContext trust(Path serverPkcs12) throws Exception {
        return context(serverPkcs12, null);
    }

    public static SSLContext client(Path serverPkcs12, Path clientPkcs12) throws Exception {
        return context(serverPkcs12, clientPkcs12);
    }

    private static SSLContext context(Path serverPkcs12, Path clientPkcs12) throws Exception {
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("server", certificate(serverPkcs12, PASSWORD));
        TrustManagerFactory trusts = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trusts.init(trust);
        javax.net.ssl.KeyManager[] keys = null;
        if (clientPkcs12 != null) {
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(load(clientPkcs12, PASSWORD), PASSWORD);
            keys = factory.getKeyManagers();
        }
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys, trusts.getTrustManagers(), null);
        return context;
    }

    private static Material export(Path directory, Path pkcs12) throws Exception {
        KeyStore store = load(pkcs12, PASSWORD);
        String alias = keyAlias(store);
        X509Certificate certificate = (X509Certificate) store.getCertificate(alias);
        PrivateKey key = (PrivateKey) store.getKey(alias, PASSWORD);
        Path certificatePem = directory.resolve("certificate.pem");
        Path keyPem = directory.resolve("private-key.pem");
        Files.writeString(certificatePem, pem("CERTIFICATE", certificate.getEncoded()));
        Files.writeString(keyPem, pem("PRIVATE KEY", key.getEncoded()));
        return new Material(pkcs12, certificatePem, keyPem, certificate);
    }

    private static PrivateKey privateKey(Path pkcs12, char[] password) throws Exception {
        KeyStore store = load(pkcs12, password);
        return (PrivateKey) store.getKey(keyAlias(store), password);
    }

    private static X509Certificate certificate(Path pkcs12, char[] password) throws Exception {
        KeyStore store = load(pkcs12, password);
        return (X509Certificate) store.getCertificate(keyAlias(store));
    }

    private static KeyStore load(Path pkcs12, char[] password) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(pkcs12)) { store.load(input, password); }
        return store;
    }

    private static String keyAlias(KeyStore store) throws Exception {
        Enumeration<String> aliases = store.aliases();
        while (aliases.hasMoreElements()) {
            String alias = aliases.nextElement();
            if (store.isKeyEntry(alias)) return alias;
        }
        throw new IllegalStateException("证书库里没有私钥");
    }

    private static byte[] pkcs1Der(RSAPrivateCrtKey key) {
        byte[] content = concat(derInteger(BigInteger.ZERO), derInteger(key.getModulus()), derInteger(key.getPublicExponent()),
                derInteger(key.getPrivateExponent()), derInteger(key.getPrimeP()), derInteger(key.getPrimeQ()),
                derInteger(key.getPrimeExponentP()), derInteger(key.getPrimeExponentQ()), derInteger(key.getCrtCoefficient()));
        return der(0x30, content);
    }

    private static byte[] derInteger(BigInteger value) { return der(0x02, value.toByteArray()); }

    private static byte[] der(int tag, byte[] content) {
        byte[] length = derLength(content.length);
        byte[] out = new byte[1 + length.length + content.length];
        out[0] = (byte) tag;
        System.arraycopy(length, 0, out, 1, length.length);
        System.arraycopy(content, 0, out, 1 + length.length, content.length);
        return out;
    }

    private static byte[] derLength(int length) {
        if (length < 128) return new byte[] {(byte) length};
        if (length < 256) return new byte[] {(byte) 0x81, (byte) length};
        return new byte[] {(byte) 0x82, (byte) (length >> 8), (byte) length};
    }

    private static byte[] concat(byte[]... parts) {
        int size = 0;
        for (byte[] part : parts) size += part.length;
        byte[] out = new byte[size];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, offset, part.length);
            offset += part.length;
        }
        return out;
    }

    static String pem(String type, byte[] der) {
        String body = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n";
    }

    private static void keytool(List<String> args) throws Exception {
        Path tool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        List<String> command = new ArrayList<>();
        command.add(tool.toString());
        command.addAll(args);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) throw new IllegalStateException(output);
    }
}
