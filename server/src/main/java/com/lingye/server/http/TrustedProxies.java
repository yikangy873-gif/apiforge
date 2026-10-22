package com.lingye.server.http;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 真实客户端 IP：只有直连地址属于 LINGYE_TRUSTED_PROXIES（IP 或 CIDR，逗号分隔）时才读取 X-Forwarded-For，
 * 从右往左跳过受信代理，取第一个不受信的地址；直连地址不受信时忽略该请求头，调用方无法伪造。
 * 只接受 IP 字面量，从不做 DNS 解析。
 */
public final class TrustedProxies {
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");
    private static final TrustedProxies NONE = new TrustedProxies(List.of());
    private final List<Range> ranges;

    private TrustedProxies(List<Range> ranges) { this.ranges = ranges; }

    public static TrustedProxies configured() {
        String raw = System.getProperty("lingye.trustedProxies", System.getenv("LINGYE_TRUSTED_PROXIES"));
        return parse(raw);
    }

    public static TrustedProxies parse(String raw) {
        if (raw == null || raw.isBlank()) return NONE;
        List<Range> ranges = new ArrayList<>();
        for (String token : raw.split(",")) {
            String value = token.trim();
            if (value.isEmpty()) continue;
            int slash = value.indexOf('/');
            byte[] address = literal(slash < 0 ? value : value.substring(0, slash));
            if (address == null) throw new IllegalArgumentException("LINGYE_TRUSTED_PROXIES 只能填写 IP 或 CIDR：" + value);
            int bits = address.length * 8;
            if (slash >= 0) {
                try { bits = Integer.parseInt(value.substring(slash + 1)); }
                catch (NumberFormatException error) { throw new IllegalArgumentException("LINGYE_TRUSTED_PROXIES 网段前缀无效：" + value, error); }
                if (bits < 0 || bits > address.length * 8) throw new IllegalArgumentException("LINGYE_TRUSTED_PROXIES 网段前缀无效：" + value);
            }
            ranges.add(new Range(address, bits));
        }
        return new TrustedProxies(List.copyOf(ranges));
    }

    /** @param peer 直连地址；@param forwardedFor X-Forwarded-For 原值，可空 */
    public String clientIp(String peer, String forwardedFor) {
        if (peer == null || peer.isBlank() || ranges.isEmpty() || !trusted(peer)) return peer;
        if (forwardedFor == null || forwardedFor.isBlank()) return peer;
        String[] hops = forwardedFor.split(",");
        String leftmost = null;
        for (int i = hops.length - 1; i >= 0; i--) {
            String hop = stripPort(hops[i].trim());
            if (literal(hop) == null) return peer;
            if (!trusted(hop)) return hop;
            leftmost = hop;
        }
        return leftmost == null ? peer : leftmost;
    }

    boolean trusted(String address) {
        byte[] bytes = literal(address);
        if (bytes == null) return false;
        for (Range range : ranges) if (range.contains(bytes)) return true;
        return false;
    }

    private static String stripPort(String hop) {
        if (hop.startsWith("[")) {
            int end = hop.indexOf(']');
            return end > 0 ? hop.substring(1, end) : hop;
        }
        int colon = hop.indexOf(':');
        if (colon > 0 && hop.indexOf(':', colon + 1) < 0 && IPV4.matcher(hop.substring(0, colon)).matches()) return hop.substring(0, colon);
        return hop;
    }

    private static byte[] literal(String value) {
        if (value == null || value.isEmpty()) return null;
        if (IPV4.matcher(value).matches()) {
            String[] parts = value.split("\\.");
            byte[] bytes = new byte[4];
            for (int i = 0; i < 4; i++) {
                int octet = Integer.parseInt(parts[i]);
                if (octet > 255) return null;
                bytes[i] = (byte) octet;
            }
            return bytes;
        }
        if (!IPV6.matcher(value).matches()) return null;
        try {
            // 加方括号后 InetAddress 只按 IPv6 字面量解析，非法时直接报错，不会退回 DNS 查询。
            byte[] bytes = InetAddress.getByName("[" + value + "]").getAddress();
            return normalize(bytes);
        } catch (Exception invalid) {
            return null;
        }
    }

    /** IPv4 映射的 IPv6（::ffff:a.b.c.d）按 IPv4 比较。 */
    private static byte[] normalize(byte[] bytes) {
        if (bytes.length != 16) return bytes;
        for (int i = 0; i < 10; i++) if (bytes[i] != 0) return bytes;
        if (bytes[10] != (byte) 0xff || bytes[11] != (byte) 0xff) return bytes;
        return new byte[] {bytes[12], bytes[13], bytes[14], bytes[15]};
    }

    private record Range(byte[] network, int bits) {
        boolean contains(byte[] address) {
            if (address.length != network.length) return false;
            int whole = bits / 8, rest = bits % 8;
            for (int i = 0; i < whole; i++) if (address[i] != network[i]) return false;
            if (rest == 0) return true;
            int mask = 0xff << (8 - rest) & 0xff;
            return (address[whole] & mask) == (network[whole] & mask);
        }
    }
}
