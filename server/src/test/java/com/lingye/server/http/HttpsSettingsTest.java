package com.lingye.server.http;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class HttpsSettingsTest {
    private static final String SECRET = "pw-wrong-9f3a";

    @TempDir Path dir;

    @Test void disabledIgnoresOtherHttpsValues() {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("LINGYE_HTTPS_PORT", "70000");
        values.put("LINGYE_HTTPS_CERT", "/no/such/certificate.pem");
        values.put("LINGYE_HTTPS_KEY_PASSWORD", SECRET);
        values.put("LINGYE_HTTPS_BASE_URL", " https://api.example.com:18443/ ");
        HttpsSettings settings = HttpsSettings.from(values);
        assertFalse(settings.enabled());
        assertEquals("https://api.example.com:18443", settings.publicBaseUrl());
        assertFalse(settings.toString().contains(SECRET));
        assertFalse(HttpsSettings.from(Map.of()).enabled());
        assertNull(HttpsSettings.from(Map.of()).publicBaseUrl());
    }

    @Test void enabledFlagOnlyAcceptsTrueOrFalse() {
        var error = assertThrows(IllegalArgumentException.class, () -> HttpsSettings.from(Map.of("LINGYE_HTTPS_ENABLED", "yes")));
        assertTrue(error.getMessage().contains("true 或 false"), error.getMessage());
        assertFalse(error.getMessage().contains("yes"), error.getMessage());
        var enabled = assertThrows(IllegalArgumentException.class, () -> HttpsSettings.from(Map.of("LINGYE_HTTPS_ENABLED", "TRUE")));
        assertTrue(enabled.getMessage().contains("必须配置"), enabled.getMessage());
    }

    @Test void publicBaseUrlRejectsUnsafeValuesWithoutEchoingThem() {
        assertEquals("https://api.example.com", HttpsSettings.publicBase("https://api.example.com"));
        assertEquals("https://[::1]:18443", HttpsSettings.publicBase("https://[::1]:18443/"));
        assertNull(HttpsSettings.publicBase("  "));
        String secret = "pw-userinfo-9f3a";
        for (String value : List.of(
                "http://127.0.0.1:18080",
                "https://user:" + secret + "@api.example.com",
                "https://api.example.com/v1",
                "https://api.example.com?q=1",
                "https://api.example.com#frag",
                "ftp://api.example.com",
                "https://",
                "http://api.example.com:0",
                "http://api.example.com:65536")) {
            var error = assertThrows(IllegalArgumentException.class, () -> HttpsSettings.from(Map.of("LINGYE_HTTPS_BASE_URL", value)), value);
            assertFalse(error.getMessage().contains(secret), error.getMessage());
            assertFalse(error.getMessage().contains(value), error.getMessage());
        }
    }

    @Test void enabledRequiresExactlyOneReadableMaterial(@TempDir Path empty) throws Exception {
        assertMessage(Map.of("LINGYE_HTTPS_ENABLED", "true"), "必须配置");
        Path cert = empty.resolve("only-cert.pem");
        Files.writeString(cert, "not a certificate");
        assertMessage(Map.of("LINGYE_HTTPS_ENABLED", "true", "LINGYE_HTTPS_CERT", cert.toString()), "必须同时配置");
        TestCertificates.Material material = TestCertificates.rsa(empty.resolve("rsa"));
        Map<String, String> both = pem(material);
        both.put("LINGYE_HTTPS_KEYSTORE", material.pkcs12().toString());
        both.put("LINGYE_HTTPS_KEYSTORE_PASSWORD", TestCertificates.PASSWORD_TEXT);
        assertMessage(both, "其中一种");
        assertMessage(Map.of("LINGYE_HTTPS_ENABLED", "true", "LINGYE_HTTPS_KEYSTORE", empty.resolve("missing.p12").toString()), "不存在或不可读");
        Path directory = empty.resolve("dir.pem");
        Files.createDirectories(directory);
        assertMessage(Map.of("LINGYE_HTTPS_ENABLED", "true", "LINGYE_HTTPS_CERT", directory.toString(), "LINGYE_HTTPS_KEY", directory.toString()), "不存在或不可读");
    }

    @Test void wrongPasswordAndMismatchDoNotLeakSecrets() throws Exception {
        TestCertificates.Material left = TestCertificates.rsa(dir.resolve("left"));
        TestCertificates.Material right = TestCertificates.rsa(dir.resolve("right"));
        Map<String, String> pkcs12 = pkcs12(left.pkcs12());
        pkcs12.put("LINGYE_HTTPS_KEYSTORE_PASSWORD", SECRET);
        assertSecretFree(assertMessage(pkcs12, "口令"), left);
        Path encrypted = TestCertificates.encryptedPkcs8(dir.resolve("enc"), left, TestCertificates.PASSWORD_TEXT);
        Map<String, String> pem = new LinkedHashMap<>();
        pem.put("LINGYE_HTTPS_ENABLED", "true");
        pem.put("LINGYE_HTTPS_CERT", left.certificatePem().toString());
        pem.put("LINGYE_HTTPS_KEY", encrypted.toString());
        pem.put("LINGYE_HTTPS_KEY_PASSWORD", SECRET);
        assertSecretFree(assertMessage(pem, "口令"), left);
        Map<String, String> mismatch = new LinkedHashMap<>();
        mismatch.put("LINGYE_HTTPS_ENABLED", "true");
        mismatch.put("LINGYE_HTTPS_CERT", left.certificatePem().toString());
        mismatch.put("LINGYE_HTTPS_KEY", right.privateKeyPem().toString());
        assertSecretFree(assertMessage(mismatch, "不匹配"), left);
    }

    @Test void clientAuthPortAndBindAreValidated() throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("bind"));
        Map<String, String> need = pkcs12(material.pkcs12());
        need.put("LINGYE_HTTPS_CLIENT_AUTH", "need");
        assertMessage(need, "客户端 CA");
        Map<String, String> auth = pkcs12(material.pkcs12());
        auth.put("LINGYE_HTTPS_CLIENT_AUTH", "want");
        assertMessage(auth, "none 或 need");
        for (String port : List.of("70000", "-1", "abc")) {
            Map<String, String> values = pkcs12(material.pkcs12());
            values.put("LINGYE_HTTPS_PORT", port);
            values.put("LINGYE_HTTPS_KEYSTORE_PASSWORD", TestCertificates.PASSWORD_TEXT + SECRET);
            assertSecretFree(assertMessage(values, "端口必须是"), material);
        }
        Map<String, String> zero = pkcs12(material.pkcs12());
        zero.put("LINGYE_HTTPS_PORT", "0");
        assertEquals(0, HttpsSettings.from(zero).port());
        Map<String, String> defaults = pkcs12(material.pkcs12());
        defaults.remove("LINGYE_HTTPS_PORT");
        defaults.remove("LINGYE_HTTPS_BIND");
        HttpsSettings settings = HttpsSettings.from(defaults);
        assertEquals(18443, settings.port());
        assertEquals("0.0.0.0", settings.bind());
        for (String bind : List.of("256.1.1.1", "bad host", "no-such-host.invalid")) {
            Map<String, String> values = pkcs12(material.pkcs12());
            values.put("LINGYE_HTTPS_BIND", bind);
            assertMessage(values, "监听地址无效");
        }
    }

    @Test void pemPkcs12EcPkcs1AndEncryptedKeysLoad() throws Exception {
        TestCertificates.Material rsa = TestCertificates.rsa(dir.resolve("rsa"));
        HttpsSettings pem = HttpsSettings.from(pem(rsa));
        assertNotNull(pem.sslContext());
        assertNotNull(pem.keyStore());
        assertFalse(pem.needClientAuth());
        assertFalse(pem.toString().contains(TestCertificates.PASSWORD_TEXT));
        assertNotNull(HttpsSettings.from(pkcs12(rsa.pkcs12())).sslContext());
        TestCertificates.Material ec = TestCertificates.ec(dir.resolve("ec"));
        assertNotNull(HttpsSettings.from(pem(ec)).sslContext());
        Map<String, String> pkcs1 = pem(rsa);
        pkcs1.put("LINGYE_HTTPS_KEY", TestCertificates.pkcs1(dir.resolve("pkcs1"), rsa).toString());
        assertNotNull(HttpsSettings.from(pkcs1).sslContext());
        Path sec1 = TestCertificates.sec1(dir.resolve("sec1"), ec);
        Map<String, String> ecSec1 = pem(ec);
        ecSec1.put("LINGYE_HTTPS_KEY", sec1.toString());
        assertNotNull(HttpsSettings.from(ecSec1).sslContext());
        Path encrypted = TestCertificates.encryptedPkcs8(dir.resolve("good-enc"), rsa, TestCertificates.PASSWORD_TEXT);
        Map<String, String> locked = pem(rsa);
        locked.put("LINGYE_HTTPS_KEY", encrypted.toString());
        locked.put("LINGYE_HTTPS_KEY_PASSWORD", TestCertificates.PASSWORD_TEXT);
        HttpsSettings unlocked = HttpsSettings.from(locked);
        assertNotNull(unlocked.sslContext());
        assertFalse(unlocked.toString().contains(TestCertificates.PASSWORD_TEXT));
        TestCertificates.ClientIdentity client = TestCertificates.client(dir.resolve("client"));
        Map<String, String> mutual = pkcs12(rsa.pkcs12());
        mutual.put("LINGYE_HTTPS_CLIENT_AUTH", "need");
        mutual.put("LINGYE_HTTPS_CLIENT_CA", client.caPem().toString());
        HttpsSettings need = HttpsSettings.from(mutual);
        assertTrue(need.needClientAuth());
        assertNotNull(need.trustStore());
        assertNotNull(need.configurator());
    }

    private static Map<String, String> pem(TestCertificates.Material material) {
        Map<String, String> values = base();
        values.put("LINGYE_HTTPS_CERT", material.certificatePem().toString());
        values.put("LINGYE_HTTPS_KEY", material.privateKeyPem().toString());
        return values;
    }

    private static Map<String, String> pkcs12(Path file) {
        Map<String, String> values = base();
        values.put("LINGYE_HTTPS_KEYSTORE", file.toString());
        values.put("LINGYE_HTTPS_KEYSTORE_PASSWORD", TestCertificates.PASSWORD_TEXT);
        return values;
    }

    private static Map<String, String> base() {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("LINGYE_HTTPS_ENABLED", "true");
        values.put("LINGYE_HTTPS_PORT", "0");
        values.put("LINGYE_HTTPS_BIND", "127.0.0.1");
        return values;
    }

    private static String assertMessage(Map<String, String> values, String expected) {
        var error = assertThrows(IllegalArgumentException.class, () -> HttpsSettings.from(values));
        assertTrue(error.getMessage().contains(expected), error.getMessage());
        assertNull(error.getCause());
        return error.getMessage();
    }

    private static void assertSecretFree(String message, TestCertificates.Material material) throws Exception {
        assertFalse(message.contains(SECRET), message);
        assertFalse(message.contains(TestCertificates.PASSWORD_TEXT), message);
        assertFalse(message.contains("BEGIN PRIVATE KEY"), message);
        assertFalse(message.contains("BEGIN RSA PRIVATE KEY"), message);
        assertFalse(message.contains("BEGIN EC PRIVATE KEY"), message);
        String body = Files.readString(material.privateKeyPem()).replace("-----BEGIN PRIVATE KEY-----", "").replace("\n", "");
        assertFalse(message.contains(body.substring(0, 40)), message);
    }
}
