package com.lingye.server.contract;

import com.lingye.server.RuleException;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import tools.jackson.databind.ObjectMapper;

/** An immutable response limit, captured once for each render or workflow execution. */
public final class ResponseBudget {
    public static final long DEFAULT_MAX_BYTES = 4L * 1024 * 1024;
    private final long maxBytes;
    private final String limit;
    private final String message;

    private ResponseBudget(long maxBytes, String limit, String message) {
        if (maxBytes < 1) throw new IllegalArgumentException("响应字节预算必须为正整数");
        this.maxBytes = maxBytes;
        this.limit = limit;
        this.message = message;
    }

    public static ResponseBudget configured() {
        String raw = System.getProperty("lingye.result.maxResponseBytes");
        long bytes = DEFAULT_MAX_BYTES;
        if (raw != null) {
            try { bytes = Long.parseLong(raw); }
            catch (NumberFormatException error) { throw new IllegalArgumentException("lingye.result.maxResponseBytes 必须为正整数", error); }
            if (bytes < 1) throw new IllegalArgumentException("lingye.result.maxResponseBytes 必须为正整数");
        }
        return of(bytes, "maxResponseBytes", "响应超过字节预算");
    }

    public static ResponseBudget of(long maxBytes, String limit, String message) {
        return new ResponseBudget(maxBytes, limit, message);
    }

    public ResponseBudget capped(long bytes, String cappedLimit, String cappedMessage) {
        return maxBytes <= bytes ? this : of(bytes, cappedLimit, cappedMessage);
    }

    public long maxBytes() { return maxBytes; }
    public Counter counter() { return new Counter(); }

    public void check(ObjectMapper mapper, Object value) { counter().check(mapper, value); }

    /** Stops the serializer as soon as the cap is crossed, without retaining the JSON bytes. */
    public boolean fits(ObjectMapper mapper, Object value) {
        Counter counter = counter();
        try { counter.check(mapper, value); return true; }
        catch (RuntimeException error) { if (counter.exceeded) return false; throw error; }
    }

    /** Reserves the complete envelope before allocating serialized data or joining the template. */
    public byte[] insertJson(ObjectMapper mapper, String template, int start, int end, Object value) {
        Counter counter = counter();
        counter.utf8(template, 0, start);
        counter.utf8(template, end, template.length());
        ByteArrayOutputStream bytes = new ByteArrayOutputStream((int)Math.min(maxBytes, 8192));
        bytes.writeBytes(template.substring(0, start).getBytes(StandardCharsets.UTF_8));
        counter.write(mapper, value, bytes);
        bytes.writeBytes(template.substring(end).getBytes(StandardCharsets.UTF_8));
        return bytes.toByteArray();
    }

    public final class Counter {
        private long used;
        private boolean exceeded;

        private Counter() {}

        public void charge(long bytes) {
            if (bytes < 0 || bytes > maxBytes - used) {
                exceeded = true;
                throw RuleException.limit(limit, message);
            }
            used += bytes;
        }

        /** The JSON representation of a key or string, including quotes and escapes. */
        public void string(String value) {
            charge(2);
            for (int index = 0; index < value.length(); index++) {
                char ch = value.charAt(index);
                if (ch == '"' || ch == '\\' || ch == '\b' || ch == '\t' || ch == '\n' || ch == '\f' || ch == '\r') charge(2);
                else if (ch < 32) charge(6);
                else if (ch < 128) charge(1);
                else if (ch < 2048) charge(2);
                else if (Character.isHighSurrogate(ch) && index + 1 < value.length() && Character.isLowSurrogate(value.charAt(index + 1))) { charge(4); index++; }
                else charge(3);
            }
        }

        private void utf8(String value, int start, int end) {
            for (int index = start; index < end; index++) {
                char ch = value.charAt(index);
                if (ch < 128) charge(1);
                else if (ch < 2048) charge(2);
                else if (Character.isHighSurrogate(ch) && index + 1 < end && Character.isLowSurrogate(value.charAt(index + 1))) { charge(4); index++; }
                else charge(3);
            }
        }

        public void check(ObjectMapper mapper, Object value) { write(mapper, value, OutputStream.nullOutputStream()); }

        private void write(ObjectMapper mapper, Object value, OutputStream target) {
            OutputStream counted = new OutputStream() {
                @Override public void write(int value) throws java.io.IOException { charge(1); target.write(value); }
                @Override public void write(byte[] value, int offset, int length) throws java.io.IOException {
                    Objects.checkFromIndexSize(offset, length, value.length);
                    charge(length);
                    target.write(value, offset, length);
                }
            };
            try { mapper.writeValue(counted, value); }
            catch (RuntimeException error) {
                // Jackson may wrap a stream exception with the current JSON path.
                if (exceeded) throw RuleException.limit(limit, message);
                throw error;
            }
        }
    }
}
