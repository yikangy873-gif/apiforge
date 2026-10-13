package com.lingye.server.engine;

import com.lingye.server.RuleException;
import com.lingye.server.contract.Platform;
import com.lingye.server.sql.ParameterPolicy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 测试与正式共用的参数校验/绑定（修 S05）。
 * 缺键才使用默认值；显式 null 由 nullable 决定。数组与 JSON 仅按显式类型绑定，值不拼接进 SQL。
 * GET 正式调用从 query string 转换标量，结构化参数首批仅支持 POST。
 */
public final class ParamBinder {
    private ParamBinder() {}

    public static Map<String, Object> bind(List<Platform.Param> params, Map<String, Object> payload) {
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, Object> source = payload == null ? Map.of() : payload;
        for (Platform.Param param : params) {
            RequestPath.Lookup lookup = RequestPath.resolve(source, param.name(), param.requestPath());
            boolean present = lookup.present();
            Object value = present ? lookup.value() : null;
            String label = RequestPath.label(param.name(), param.requestPath());
            if (!present && param.hasDefault()) value = param.defaultValue();
            else if (!present && param.required()) throw RuleException.bad("缺少参数 " + label, param.name());
            if (value == null) {
                if (!param.nullable()) throw RuleException.bad("参数不允许为空：" + label, param.name());
                values.put(param.name(), typed(param, null));
                continue;
            }
            requireWithinLimits(param, value);
            if (!valueOk(param, value)) {
                throw RuleException.bad("参数类型不对：" + label, param.name());
            }
            values.put(param.name(), typed(param, value));
        }
        return values;
    }

    public record TypedValue(String pgType, Object value) {}

    private static Object typed(Platform.Param param, Object value) {
        return switch (param.type()) {
            case "array" -> new TypedValue(switch (param.itemType()) {
                case "integer" -> "int8"; case "number" -> "numeric"; case "boolean" -> "bool"; default -> "text";
            }, "integer".equals(param.itemType()) && value instanceof List<?> list ? list.stream().map(item -> integerArrayValue(item,param.name())).toList() : value);
            case "json", "jsonb" -> new TypedValue(param.type(), value);
            default -> value;
        };
    }

    private static Long integerArrayValue(Object value,String name) {
        try { return new BigDecimal(value.toString()).longValueExact(); }
        catch (ArithmeticException | NumberFormatException error) { throw RuleException.bad("整数数组元素超出 bigint 范围："+name,name); }
    }

    private static void requireWithinLimits(Platform.Param param,Object value) {
        if (value == null) return;
        if ("array".equals(param.type()) && value instanceof List<?> list) {
            if (list.size() > 10000) throw RuleException.bad("数组参数最多 10000 项："+param.name(),param.name());
            if ("integer".equals(param.itemType())) for (Object item : list) if (integral(item)) integerArrayValue(item,param.name());
        }
        if (java.util.Set.of("json","jsonb").contains(param.type())) {
            jsonComplexity(value, 0, new int[]{0}, param.name());
            if (new tools.jackson.databind.ObjectMapper().writeValueAsBytes(value).length > 256 * 1024)
                throw RuleException.bad("JSON 参数超过 256 KiB："+param.name(),param.name());
        }
    }

    private static void jsonComplexity(Object value,int depth,int[] nodes,String name) {
        if (depth > 32 || ++nodes[0] > 10000) throw RuleException.bad("JSON 参数最多 32 层、10000 个值："+name,name);
        if (value instanceof Map<?,?> map) for (Object item : map.values()) jsonComplexity(item,depth+1,nodes,name);
        else if (value instanceof List<?> list) for (Object item : list) jsonComplexity(item,depth+1,nodes,name);
    }

    private static boolean valueOk(Platform.Param param,Object value) {
        if ("array".equals(param.type())) return value instanceof List<?> list && list.stream().allMatch(item -> item != null && typeOk(param.itemType(),item));
        if ("json".equals(param.type()) || "jsonb".equals(param.type())) return value instanceof Map || value instanceof List;
        return typeOk(param.type(),value);
    }

    public static void validateDefinition(Platform.Param param) {
        if ("array".equals(param.type()) && !java.util.Set.of("integer","number","string","boolean").contains(param.itemType() == null ? "" : param.itemType()))
            throw RuleException.bad("数组参数必须声明受支持的元素类型："+param.name(),param.name());
        if (param.required() && param.hasDefault()) throw RuleException.bad("必填参数不能同时配置默认值：" + param.name(), param.name());
        if (!param.required() && !param.nullable() && !param.hasDefault()) throw RuleException.bad("可选且不可空的参数必须配置默认值：" + param.name(), param.name());
        if (param.hasDefault()) {
            Object value = param.defaultValue();
            requireWithinLimits(param, value);
            if (value == null ? !param.nullable() : !valueOk(param, value)) {
                throw RuleException.bad("参数默认值类型不对：" + param.name(), param.name());
            }
        }
    }

    /**
     * GET：解析 query，按参数声明类型把字符串转成标量，再走同一套 bind。
     * 未声明的 query 键忽略；同名多值取首次出现。
     */
    public static Map<String, Object> payloadFromQuery(List<Platform.Param> params, String query) {
        Map<String, String> raw = parseQuery(query);
        Map<String, Object> payload = new LinkedHashMap<>();
        if (params == null) return payload;
        for (Platform.Param param : params) {
            RequestPath.rejectGet(param.name(), param.requestPath());
            if (ParameterPolicy.structured(param.type())) throw RuleException.bad("数组和 JSON 参数首批仅支持 POST："+param.name(),param.name());
            if (!raw.containsKey(param.name())) continue;
            payload.put(param.name(), coerceQueryValue(param.type(), raw.get(param.name()), param.name()));
        }
        return payload;
    }

    public static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new LinkedHashMap<>();
        if (query == null || query.isBlank()) return out;
        for (String part : query.split("&")) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String key = eq < 0 ? part : part.substring(0, eq);
            String val = eq < 0 ? "" : part.substring(eq + 1);
            key = URLDecoder.decode(key, StandardCharsets.UTF_8);
            val = URLDecoder.decode(val, StandardCharsets.UTF_8);
            if (key.isEmpty()) continue;
            out.putIfAbsent(key, val);
        }
        return out;
    }

    static Object coerceQueryValue(String type, String raw, String name) {
        if (raw == null) return null;
        String s = raw;
        try {
            return switch (type == null ? "" : type) {
                case "string" -> s;
                case "integer" -> {
                    String t = s.trim();
                    if (t.isEmpty() || t.indexOf('.') >= 0 || t.indexOf('e') >= 0 || t.indexOf('E') >= 0) {
                        throw RuleException.bad("参数类型不对：" + name, name);
                    }
                    yield new BigInteger(t);
                }
                case "number" -> {
                    String t = s.trim();
                    if (t.isEmpty()) throw RuleException.bad("参数类型不对：" + name, name);
                    yield new BigDecimal(t);
                }
                case "boolean" -> {
                    if ("true".equalsIgnoreCase(s) || "false".equalsIgnoreCase(s)) yield Boolean.parseBoolean(s);
                    throw RuleException.bad("参数类型不对：" + name, name);
                }
                default -> throw RuleException.bad("参数类型不对：" + name, name);
            };
        } catch (NumberFormatException e) {
            throw RuleException.bad("参数类型不对：" + name, name);
        }
    }

    static boolean typeOk(String type, Object value) {
        return switch (type) {
            case "string" -> value instanceof String;
            case "integer" -> integral(value);
            case "number" -> value instanceof Number;
            case "boolean" -> value instanceof Boolean;
            case "null" -> false;
            default -> false;
        };
    }

    static boolean integral(Object value) {
        if (value instanceof BigInteger || value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) return true;
        if (value instanceof BigDecimal decimal) return decimal.stripTrailingZeros().scale() <= 0;
        if (value instanceof Double || value instanceof Float) {
            double number = ((Number) value).doubleValue();
            return Double.isFinite(number) && number == Math.rint(number);
        }
        return false;
    }
}
