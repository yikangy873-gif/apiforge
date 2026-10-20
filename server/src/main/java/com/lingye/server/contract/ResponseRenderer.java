package com.lingye.server.contract;

import com.lingye.server.RuleException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;

/** Shared by test previews and published invocations. Rendering never executes SQL. */
public final class ResponseRenderer {
    private final ObjectMapper mapper;
    public ResponseRenderer(ObjectMapper mapper) { this.mapper = mapper; }
    public record Config(String responseShape, String responseTemplate, String successCode,
                         String successMessage, String failureCode, String failureMessage, String responseEncoding, String responseScript) {
        public Config(String shape,String template,String code,String message,String failureCode,String failureMessage,String encoding) {
            this(shape,template,code,message,failureCode,failureMessage,encoding,"");
        }
        @Override public String toString() {
            String legacy="Config[responseShape="+responseShape+", responseTemplate="+responseTemplate+", successCode="+successCode+", successMessage="+successMessage+", failureCode="+failureCode+", failureMessage="+failureMessage+", responseEncoding="+responseEncoding+"]";
            return responseScript==null||responseScript.isBlank()?legacy:legacy+"\nresponseScript="+responseScript;
        }
    }
    private record Placeholder(String name, int start, int end, boolean inString) {}

    public void validateTemplate(String template) { if (template != null && !template.isBlank()) requirePlaceholder(template); }

    public Object failure(Config config, String reason, String errorId) {
        if (config.responseScript != null && !config.responseScript.isBlank()) return null;
        if (config.responseTemplate == null || config.responseTemplate.isBlank()) return null;
        ResponseBudget budget = ResponseBudget.configured();
        Placeholder hit = requirePlaceholder(config.responseTemplate, budget);
        byte[] filled = budget.insertJson(mapper, config.responseTemplate, hit.start, hit.end, null);
        Object result = applyCodes(config, mapper.readTree(filled), false, reason);
        if (result instanceof ObjectNode node && errorId != null && !errorId.isBlank()) node.put("errorId", errorId);
        budget.check(mapper, result);
        return result;
    }

    public Map<String, Object> preview(int status, Object body) {
        boolean omitted = !ResponseBudget.of(256 * 1024, "maxPreviewBytes", "响应预览超过 256 KiB").fits(mapper, body);
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("status", status);
        preview.put("body", omitted ? null : body);
        preview.put("omitted", omitted);
        return preview;
    }

    /** rows 包一层；array 是数组本身；object 是第一条，没有行则 JSON null。 */
    private static Object shaped(String responseShape, List<Map<String, Object>> rows) {
        String shape = responseShape == null || responseShape.isBlank() ? "rows" : responseShape;
        return switch (shape) {
            case "array" -> rows;
            case "object" -> rows.isEmpty() ? NullNode.getInstance() : rows.get(0);
            default -> {
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("rows", rows);
                yield response;
            }
        };
    }

    /** 空模板沿用 responseShape。有模板时占位也按 responseShape 填（不再按行数决定对象/数组/null）。 */
    public Object render(Config endpoint, List<Map<String, Object>> rows) {
        return render(endpoint, rows, null);
    }

    public Object render(Config endpoint, List<Map<String, Object>> rows,
                         com.lingye.server.transform.GroovyResponseTransform.RuntimeContext context) {
        ResponseBudget budget = ResponseBudget.configured();
        if (endpoint.responseScript != null && !endpoint.responseScript.isBlank()) {
            Object result = context == null
                    ? com.lingye.server.transform.GroovyResponseTransform.evaluate(endpoint.responseScript, rows)
                    : com.lingye.server.transform.GroovyResponseTransform.evaluate(endpoint.responseScript, rows, context);
            budget.check(mapper, result);
            return result;
        }
        String template = endpoint.responseTemplate;
        Object data = shaped(endpoint.responseShape, rows);
        if (template == null || template.isBlank()) { budget.check(mapper, data); return data; }
        Placeholder hit = requirePlaceholder(template, budget);
        byte[] filled = budget.insertJson(mapper, template, hit.start, hit.end, data);
        try (JsonParser parser = mapper.createParser(filled)) {
            JsonNode node = mapper.readTree(parser);
            if (parser.nextToken() != null) throw RuleException.bad("返回外壳换成数据后不是合法 JSON", "responseTemplate");
            Object result = applyCodes(endpoint, node, true, null);
            budget.check(mapper, result);
            return result;
        } catch (RuleException e) {
            throw e;
        } catch (RuntimeException e) {
            throw RuleException.bad("返回外壳换成数据后不是合法 JSON", "responseTemplate");
        }
    }

    /** 外壳里写死的 code、message 用配置盖掉，避免两套字打架。没有这两项就不加。 */
    public static Object applyCodes(Config endpoint, Object presented, boolean success, String failureReason) {
        if (!(presented instanceof ObjectNode object)) return presented;
        if (object.has("code")) object.put("code", success ? shown(endpoint.successCode, "0000") : shown(endpoint.failureCode, "9999"));
        if (object.has("message")) {
            String message = success ? shown(endpoint.successMessage, "成功") : (failureReason == null || failureReason.isBlank() ? shown(endpoint.failureMessage, "失败") : failureReason);
            object.put("message", message);
        }
        return object;
    }

    private static String shown(String value, String fallback) { return value == null || value.isBlank() ? fallback : value; }

    private Placeholder requirePlaceholder(String raw) { return requirePlaceholder(raw, ResponseBudget.configured()); }

    private Placeholder requirePlaceholder(String raw, ResponseBudget budget) {
        List<Placeholder> hits = placeholders(raw);
        if (hits.size() != 1) {
            throw RuleException.bad("返回外壳必须有且只有一处 {{名字}}。名字可以自己定，例如 {{data}} 或 {{dataObj}}", "responseTemplate");
        }
        Placeholder hit = hits.get(0);
        if (hit.inString) throw RuleException.bad("返回外壳的 {{" + hit.name + "}} 不能写在 JSON 字符串引号里", "responseTemplate");
        // Syntax uses null even when the real placeholder is a smaller empty object/array.
        long syntaxBytes = budget.maxBytes() > Long.MAX_VALUE - 4 ? Long.MAX_VALUE : budget.maxBytes() + 4;
        byte[] filled = ResponseBudget.of(syntaxBytes, "maxResponseBytes", "响应超过字节预算")
                .insertJson(mapper, raw, hit.start, hit.end, null);
        try (JsonParser parser = mapper.createParser(filled)) {
            mapper.readTree(parser);
            if (parser.nextToken() != null) throw RuleException.bad("返回外壳换成数据后不是合法 JSON", "responseTemplate");
        } catch (RuleException e) {
            throw e;
        } catch (RuntimeException e) {
            throw RuleException.bad("返回外壳换成数据后不是合法 JSON", "responseTemplate");
        }
        return hit;
    }

    /** 名字是字母或下划线开头，后面可以是字母、数字、下划线。引号里的也计数。 */
    private static List<Placeholder> placeholders(String raw) {
        List<Placeholder> hits = new ArrayList<>();
        boolean inString = false;
        boolean escape = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (inString) {
                if (escape) {
                    escape = false;
                    continue;
                }
                if (c == '\\') {
                    escape = true;
                    continue;
                }
                if (c == '"') {
                    inString = false;
                    continue;
                }
            } else if (c == '"') {
                inString = true;
                continue;
            }
            int end = placeholderEnd(raw, i);
            if (end > i) {
                hits.add(new Placeholder(raw.substring(i + 2, end - 2), i, end, inString));
                if (hits.size() > 1) return hits;
                i = end - 1;
            }
        }
        return hits;
    }

    private static int placeholderEnd(String raw, int start) {
        if (start + 4 > raw.length() || raw.charAt(start) != '{' || raw.charAt(start + 1) != '{') return -1;
        int i = start + 2;
        if (i >= raw.length() || !nameStart(raw.charAt(i))) return -1;
        i++;
        while (i < raw.length() && namePart(raw.charAt(i))) i++;
        if (i + 1 >= raw.length() || raw.charAt(i) != '}' || raw.charAt(i + 1) != '}') return -1;
        return i + 2;
    }

    private static boolean nameStart(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
    }

    private static boolean namePart(char c) {
        return nameStart(c) || (c >= '0' && c <= '9');
    }

}
