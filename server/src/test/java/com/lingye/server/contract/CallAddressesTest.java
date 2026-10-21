package com.lingye.server.contract;

import com.lingye.server.http.HttpsSettings;
import com.lingye.server.http.PublicHttpSettings;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CallAddressesTest {
    @Test void unconfiguredPortsFallBackToTheLocalAddressForEveryTransport() {
        CallAddresses addresses = new CallAddresses();
        addresses.listenPort(18080);
        for (String transport : new String[] {"https", "http", null}) {
            assertEquals(List.of("POST http://127.0.0.1:18080/api/open/a/b"), addresses.addresses("POST", "/api/open/a/b", transport));
        }
        // 两个对外端口都未启用时，both 的两条地址相同，只保留一条。
        assertEquals(List.of("POST http://127.0.0.1:18080/x"), addresses.addresses("POST", "/x", "both"));
        Map<String, Object> transport = addresses.publicTransport();
        assertEquals(Map.of("enabled", false), Map.of("enabled", ((Map<?, ?>) transport.get("https")).get("enabled")));
        assertNull(((Map<?, ?>) transport.get("http")).get("baseUrl"));
    }

    @Test void configuredBaseUrlsAndBoundPortsFollowThePublishedTransport() {
        CallAddresses addresses = new CallAddresses();
        addresses.listenPort(18080);
        addresses.configure(HttpsSettings.from(Map.of("LINGYE_HTTPS_BASE_URL", "https://api.example.com")),
                PublicHttpSettings.from(Map.of("LINGYE_PUBLIC_HTTP_ENABLED", "true", "LINGYE_PUBLIC_HTTP_PORT", "0")),
                () -> -1, () -> 18090);
        assertEquals(List.of("GET https://api.example.com/q"), addresses.addresses("GET", "/q", "https"));
        assertEquals(List.of("GET http://127.0.0.1:18090/q"), addresses.addresses("GET", "/q", "http"));
        assertEquals(List.of("GET https://api.example.com/q", "GET http://127.0.0.1:18090/q"), addresses.addresses("GET", "/q", "both"));
        addresses.httpsBaseUrl(" ");
        assertEquals(List.of("GET http://127.0.0.1:18080/q"), addresses.addresses("GET", "/q", "https"), "HTTPS 未启用且无前缀时回退本机");
        Map<?, ?> http = (Map<?, ?>) addresses.publicTransport().get("http");
        assertEquals(18090, http.get("port"));
        assertEquals("http://127.0.0.1:18090", http.get("baseUrl"));
    }
}
