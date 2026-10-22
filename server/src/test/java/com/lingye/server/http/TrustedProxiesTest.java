package com.lingye.server.http;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TrustedProxiesTest {
    private final TrustedProxies nginx = TrustedProxies.parse("10.0.0.5, 10.1.0.0/16, fd00::/8");

    @Test void untrustedPeerIgnoresForwardedForSoCallersCannotSpoof() {
        assertEquals("203.0.113.9", nginx.clientIp("203.0.113.9", "1.2.3.4"));
        assertEquals("203.0.113.9", TrustedProxies.parse("").clientIp("203.0.113.9", "1.2.3.4"));
    }

    @Test void trustedPeerTakesFirstUntrustedHopFromTheRight() {
        assertEquals("198.51.100.7", nginx.clientIp("10.0.0.5", "198.51.100.7"));
        // 调用方自己伪造的最左项被跳过：取最右边第一个不受信的地址。
        assertEquals("198.51.100.7", nginx.clientIp("10.0.0.5", "6.6.6.6, 198.51.100.7, 10.1.2.3"));
        assertEquals("198.51.100.7", nginx.clientIp("10.1.9.9", "198.51.100.7:51234"));
        assertEquals("2001:db8::1", nginx.clientIp("fd12::1", "[2001:db8::1]:443"));
    }

    @Test void missingOrGarbageForwardedForFallsBackToPeer() {
        assertEquals("10.0.0.5", nginx.clientIp("10.0.0.5", null));
        assertEquals("10.0.0.5", nginx.clientIp("10.0.0.5", "not-an-ip"));
        assertEquals("10.0.0.5", nginx.clientIp("10.0.0.5", "999.1.1.1"));
        assertEquals("10.0.0.5", nginx.clientIp("10.0.0.5", "abc:def:zz"));
        // 全部是受信代理时取最左项。
        assertEquals("10.1.0.1", nginx.clientIp("10.0.0.5", "10.1.0.1, 10.1.0.2"));
    }

    @Test void ipv4MappedAddressesMatchIpv4Ranges() {
        assertEquals("198.51.100.7", nginx.clientIp("::ffff:10.0.0.5", "198.51.100.7"));
    }

    @Test void configurationAcceptsOnlyLiteralsAndValidPrefixes() {
        assertThrows(IllegalArgumentException.class, () -> TrustedProxies.parse("nginx.internal"));
        assertThrows(IllegalArgumentException.class, () -> TrustedProxies.parse("10.0.0.0/33"));
        assertThrows(IllegalArgumentException.class, () -> TrustedProxies.parse("10.0.0.0/x"));
        assertTrue(TrustedProxies.parse("0.0.0.0/0").trusted("8.8.8.8"));
        assertFalse(TrustedProxies.parse("10.0.0.0/8").trusted("11.0.0.1"));
    }
}
