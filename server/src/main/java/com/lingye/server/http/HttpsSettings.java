package com.lingye.server.http;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.UnrecoverableKeyException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.crypto.BadPaddingException;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import org.springframework.boot.ssl.pem.PemContent;

/**
 * 对外业务 HTTPS。总开关关闭时不读取其它 HTTPS 变量。调用地址前缀始终读取，且只允许 https。
 * 抛出的错误只说明原因，不得带出口令或私钥内容。
 */
public final class HttpsSettings {
    public static final int DEFAULT_PORT = 18443;
    public static final String DEFAULT_BIND = "0.0.0.0";
    /**
     * Tomcat {@code SSLHostConfig#setProtocols} 从空集加上这两项，因此只开 TLSv1.2 和 TLSv1.3。
     * JDK 监听器使用 {@link #PROTOCOL_NAMES}，不走这串前缀语法。
     */
    public static final String ENABLED_PROTOCOLS = "+TLSv1.2,+TLSv1.3";
    private static final String[] PROTOCOL_NAMES = {"TLSv1.3", "TLSv1.2"};
    private static final String ALIAS = "lingye";

    private final boolean enabled;
    private final int port;
    private final String bind;
    private final InetAddress bindAddress;
    private final String publicBaseUrl;
    private final boolean needClientAuth;
    private final KeyStore keyStore;
    private final char[] keyPassword;
    private final String keyAlias;
    private final KeyStore trustStore;
    private final SSLContext sslContext;

    private HttpsSettings(boolean enabled, int port, String bind, InetAddress bindAddress, String publicBaseUrl,
                          boolean needClientAuth, KeyStore keyStore, char[] keyPassword, String keyAlias,
                          KeyStore trustStore, SSLContext sslContext) {
        this.enabled = enabled;
        this.port = port;
        this.bind = bind;
        this.bindAddress = bindAddress;
        this.publicBaseUrl = publicBaseUrl;
        this.needClientAuth = needClientAuth;
        this.keyStore = keyStore;
        this.keyPassword = keyPassword;
        this.keyAlias = keyAlias;
        this.trustStore = trustStore;
        this.sslContext = sslContext;
    }

    public static HttpsSettings configured() { return from(System.getenv()); }

    /** 只接受 true / false（空白视为 false）。其它取值在启动时失败。 */
    public static boolean requested(String raw) {
        return PublicListenerSettings.flag(raw, "LINGYE_HTTPS_ENABLED");
    }

    public static HttpsSettings from(Map<String, String> environment) {
        String baseUrl = publicBase(environment == null ? null : environment.get("LINGYE_HTTPS_BASE_URL"));
        if (environment == null || !requested(environment.get("LINGYE_HTTPS_ENABLED"))) return disabled(baseUrl);
        int port = port(environment.get("LINGYE_HTTPS_PORT"));
        String bind = text(environment.get("LINGYE_HTTPS_BIND"), DEFAULT_BIND);
        InetAddress address = bindAddress(bind);
        boolean needClient = clientAuth(environment.get("LINGYE_HTTPS_CLIENT_AUTH"));
        Material material = loadIdentity(environment);
        KeyStore trust = needClient ? loadClientCa(environment.get("LINGYE_HTTPS_CLIENT_CA")) : null;
        SSLContext context = sslContext(material.store, material.password, trust);
        return new HttpsSettings(true, port, bind, address, baseUrl, needClient, material.store, material.password,
                material.alias, trust, context);
    }

    public boolean enabled() { return enabled; }
    public int port() { return port; }
    public String bind() { return bind; }
    public InetAddress bindAddress() { return bindAddress; }
    /** 已去掉末尾斜杠；未配置时为 null，调用地址仍用本机 HTTP 端口。 */
    public String publicBaseUrl() { return publicBaseUrl; }
    public boolean needClientAuth() { return needClientAuth; }
    public KeyStore keyStore() { return keyStore; }
    public String keyAlias() { return keyAlias; }
    public KeyStore trustStore() { return trustStore; }
    public SSLContext sslContext() { return sslContext; }

    /** Tomcat 解锁内存证书库用的口令，不是用户配置的口令。不要写入日志。 */
    public String keyStorePassword() {
        return keyPassword == null ? "" : new String(keyPassword);
    }

    public HttpsConfigurator configurator() {
        if (!enabled || sslContext == null) throw new IllegalStateException("HTTPS 未启用");
        return new HttpsConfigurator(sslContext) {
            @Override public void configure(HttpsParameters parameters) {
                SSLParameters ssl = getSSLContext().getDefaultSSLParameters();
                ssl.setProtocols(PROTOCOL_NAMES.clone());
                if (needClientAuth) ssl.setNeedClientAuth(true);
                parameters.setProtocols(PROTOCOL_NAMES.clone());
                parameters.setSSLParameters(ssl);
                // setSSLParameters 会覆盖客户端认证标志，强制双向 TLS 必须放在最后。
                if (needClientAuth) parameters.setNeedClientAuth(true);
            }
        };
    }

    @Override public String toString() {
        return "HttpsSettings[enabled=" + enabled + ",port=" + port + ",bind=" + bind
                + ",clientAuth=" + (needClientAuth ? "need" : "none") + "]";
    }

    private static HttpsSettings disabled(String publicBaseUrl) {
        return new HttpsSettings(false, DEFAULT_PORT, DEFAULT_BIND, null, publicBaseUrl, false, null, null, null, null, null);
    }

    private static int port(String raw) {
        return PublicListenerSettings.port(raw, DEFAULT_PORT, "HTTPS 端口必须是 0 到 65535 的整数");
    }

    private static InetAddress bindAddress(String bind) {
        return PublicListenerSettings.bindAddress(bind, "HTTPS 监听地址无效");
    }

    private static boolean clientAuth(String raw) {
        String value = raw == null || raw.isBlank() ? "none" : raw.trim();
        if ("none".equals(value)) return false;
        if ("need".equals(value)) return true;
        throw new IllegalArgumentException("LINGYE_HTTPS_CLIENT_AUTH 只能是 none 或 need");
    }

    /** 规范化后的 https 前缀；空白表示未配置。非法值直接失败，信息里不回显原文。 */
    static String publicBase(String raw) {
        return PublicListenerSettings.baseUrl(raw, "https");
    }

    private static Material loadIdentity(Map<String, String> environment) {
        String cert = text(environment.get("LINGYE_HTTPS_CERT"), "");
        String key = text(environment.get("LINGYE_HTTPS_KEY"), "");
        String keystore = text(environment.get("LINGYE_HTTPS_KEYSTORE"), "");
        boolean pem = !cert.isEmpty() || !key.isEmpty();
        boolean pkcs12 = !keystore.isEmpty();
        if (!cert.isEmpty() != !key.isEmpty()) throw new IllegalArgumentException("PEM 方式必须同时配置证书文件和私钥文件");
        if (pem && pkcs12) throw new IllegalArgumentException("HTTPS 证书只能配置 PEM 或 PKCS12 其中一种");
        if (!pem && !pkcs12) throw new IllegalArgumentException("启用 HTTPS 时必须配置 PEM 证书和私钥，或 PKCS12 证书库");
        return pem ? loadPem(cert, key, blankToNull(environment.get("LINGYE_HTTPS_KEY_PASSWORD")))
                : loadPkcs12(keystore, blankToNull(environment.get("LINGYE_HTTPS_KEYSTORE_PASSWORD")));
    }

    private static Material loadPem(String certificatePath, String keyPath, String password) {
        Path certificateFile = readable(certificatePath, "HTTPS 证书文件");
        Path keyFile = readable(keyPath, "HTTPS 私钥文件");
        String certificateText = readText(certificateFile, "HTTPS 证书文件");
        String keyText = readText(keyFile, "HTTPS 私钥文件");
        List<X509Certificate> certificates;
        try {
            certificates = PemContent.of(certificateText).getCertificates();
        } catch (RuntimeException error) {
            throw new IllegalArgumentException("无法读取 HTTPS 证书");
        }
        if (certificates == null || certificates.isEmpty()) throw new IllegalArgumentException("无法读取 HTTPS 证书");
        PrivateKey privateKey;
        try {
            privateKey = PemContent.of(keyText).getPrivateKey(password);
        } catch (RuntimeException error) {
            if (encryptedPem(keyText) || passwordProblem(error)) throw new IllegalArgumentException("证书或私钥口令错误");
            throw new IllegalArgumentException("无法读取 HTTPS 私钥");
        }
        if (privateKey == null) throw new IllegalArgumentException("无法读取 HTTPS 私钥");
        return material(privateKey, chain(privateKey, certificates));
    }

    private static Material loadPkcs12(String keystorePath, String password) {
        Path file = readable(keystorePath, "HTTPS 证书库");
        char[] secret = password == null ? new char[0] : password.toCharArray();
        try {
            KeyStore stored = KeyStore.getInstance("PKCS12");
            try (InputStream input = Files.newInputStream(file)) {
                stored.load(input, secret);
            }
            String alias = null;
            Enumeration<String> aliases = stored.aliases();
            while (aliases.hasMoreElements()) {
                String candidate = aliases.nextElement();
                if (stored.isKeyEntry(candidate)) { alias = candidate; break; }
            }
            if (alias == null) throw new IllegalArgumentException("HTTPS 证书库里没有私钥");
            KeyStore.Entry entry = stored.getEntry(alias, new KeyStore.PasswordProtection(secret));
            if (!(entry instanceof KeyStore.PrivateKeyEntry privateEntry)) throw new IllegalArgumentException("HTTPS 证书库里没有私钥");
            Certificate[] chain = privateEntry.getCertificateChain();
            if (chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate leaf))
                throw new IllegalArgumentException("HTTPS 证书库里没有证书");
            if (!matches(privateEntry.getPrivateKey(), leaf.getPublicKey()))
                throw new IllegalArgumentException("私钥与证书不匹配");
            return material(privateEntry.getPrivateKey(), chain);
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (IOException | GeneralSecurityException error) {
            if (passwordProblem(error)) throw new IllegalArgumentException("证书或私钥口令错误");
            throw new IllegalArgumentException("无法读取 HTTPS 证书库");
        } finally {
            java.util.Arrays.fill(secret, '\0');
        }
    }

    private static KeyStore loadClientCa(String path) {
        if (path == null || path.isBlank()) throw new IllegalArgumentException("双向 TLS 必须配置客户端 CA 证书");
        Path file = readable(path, "客户端 CA 证书");
        List<X509Certificate> certificates;
        try {
            certificates = PemContent.load(file).getCertificates();
        } catch (IOException | RuntimeException error) {
            throw new IllegalArgumentException("无法读取客户端 CA 证书");
        }
        if (certificates == null || certificates.isEmpty()) throw new IllegalArgumentException("无法读取客户端 CA 证书");
        try {
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            for (int i = 0; i < certificates.size(); i++) trust.setCertificateEntry("client-ca-" + (i + 1), certificates.get(i));
            return trust;
        } catch (GeneralSecurityException | IOException error) {
            throw new IllegalArgumentException("无法读取客户端 CA 证书");
        }
    }

    private static Certificate[] chain(PrivateKey privateKey, List<X509Certificate> certificates) {
        X509Certificate leaf = null;
        List<X509Certificate> rest = new ArrayList<>();
        for (X509Certificate certificate : certificates) {
            if (leaf == null && matches(privateKey, certificate.getPublicKey())) leaf = certificate;
            else rest.add(certificate);
        }
        if (leaf == null) throw new IllegalArgumentException("私钥与证书不匹配");
        Certificate[] chain = new Certificate[rest.size() + 1];
        chain[0] = leaf;
        for (int i = 0; i < rest.size(); i++) chain[i + 1] = rest.get(i);
        return chain;
    }

    private static boolean matches(PrivateKey privateKey, PublicKey publicKey) {
        try {
            String algorithm = switch (publicKey.getAlgorithm()) {
                case "EC" -> "SHA256withECDSA";
                case "RSA" -> "SHA256withRSA";
                case "Ed25519", "EdDSA" -> "Ed25519";
                default -> "SHA256with" + publicKey.getAlgorithm();
            };
            byte[] probe = "lingye-https-key-check".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Signature signature = Signature.getInstance(algorithm);
            signature.initSign(privateKey);
            signature.update(probe);
            byte[] signed = signature.sign();
            signature.initVerify(publicKey);
            signature.update(probe);
            return signature.verify(signed);
        } catch (GeneralSecurityException error) {
            return false;
        }
    }

    private static Material material(PrivateKey privateKey, Certificate[] chain) {
        char[] password = randomPassword();
        try {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setKeyEntry(ALIAS, privateKey, password, chain);
            return new Material(store, password, ALIAS);
        } catch (GeneralSecurityException | IOException error) {
            java.util.Arrays.fill(password, '\0');
            throw new IllegalArgumentException("无法读取 HTTPS 证书");
        }
    }

    private static SSLContext sslContext(KeyStore keyStore, char[] password, KeyStore trustStore) {
        try {
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(keyStore, password);
            TrustManager[] trust = null;
            if (trustStore != null) {
                TrustManagerFactory trusts = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                trusts.init(trustStore);
                trust = trusts.getTrustManagers();
            }
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys.getKeyManagers(), trust, null);
            return context;
        } catch (GeneralSecurityException error) {
            if (passwordProblem(error)) throw new IllegalArgumentException("证书或私钥口令错误");
            throw new IllegalArgumentException("无法读取 HTTPS 证书");
        }
    }

    private static char[] randomPassword() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).toCharArray();
    }

    private static boolean encryptedPem(String text) {
        String upper = text.toUpperCase(Locale.ROOT);
        return upper.contains("BEGIN ENCRYPTED PRIVATE KEY") || upper.contains("PROC-TYPE: 4,ENCRYPTED");
    }

    private static boolean passwordProblem(Throwable error) {
        for (Throwable current = error; current != null && current.getCause() != current; current = current.getCause()) {
            if (current instanceof UnrecoverableKeyException || current instanceof BadPaddingException) return true;
            String message = current.getMessage();
            if (message == null) continue;
            String lower = message.toLowerCase(Locale.ROOT);
            if (lower.contains("password") || lower.contains("decrypt") || lower.contains("mac verify")
                    || lower.contains("keystore password") || lower.contains("bad padding")) return true;
        }
        return false;
    }

    private static Path readable(String raw, String label) {
        Path path;
        try { path = Path.of(raw); }
        catch (RuntimeException error) { throw new IllegalArgumentException(label + "不存在或不可读"); }
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) throw new IllegalArgumentException(label + "不存在或不可读");
        return path;
    }

    private static String readText(Path path, String label) {
        try { return Files.readString(path); }
        catch (IOException error) { throw new IllegalArgumentException(label + "不存在或不可读"); }
    }

    private static String text(String raw, String fallback) { return raw == null || raw.isBlank() ? fallback : raw.trim(); }
    private static String blankToNull(String raw) { return raw == null || raw.isBlank() ? null : raw; }

    private record Material(KeyStore store, char[] password, String alias) {}
}
