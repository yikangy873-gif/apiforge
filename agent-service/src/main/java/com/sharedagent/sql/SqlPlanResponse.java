package com.sharedagent.sql;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static com.sharedagent.sql.SqlProposalValidator.*;

/** Compiles supported response examples without asking the model to write executable text. */
public final class SqlPlanResponse {
    private static final Set<String> PROTOCOL_FIELDS = Set.of("code", "success", "msg", "message", "resultCode", "resultMessage");
    private static final Set<String> FORBIDDEN_KEYS = Set.of("class", "metaClass", "classLoader", "binding", "this", "super",
        "owner", "delegate", "thisObject", "__proto__", "prototype", "constructor");
    private static final JsonMapper EXAMPLE_JSON = JsonMapper.builder()
        .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
        .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private record Plan(List<String> fields, String script, JsonNode sampleRow, boolean singleObject) {}

    private SqlPlanResponse() {}

    /** Returns SQL aliases required by the unique row example, in its original field order. */
    public static List<String> fields(JsonNode context) {
        Plan plan = plan(context);
        return plan == null ? List.of() : plan.fields();
    }

    public static boolean isSingleObject(JsonNode context) {
        Plan plan = plan(context);
        return plan != null && plan.singleObject();
    }

    public static JsonNode sampleRow(JsonNode context) {
        Plan plan = plan(context);
        return plan == null ? null : plan.sampleRow();
    }

    /** Shape is parsed by the program; the model only maps the listed business fields. */
    public static String guidance(JsonNode context) {
        Plan plan=plan(context);
        if(plan==null)return "\n本轮没有响应示例，默认返回查询行列表。";
        return "\n程序已解析本轮最新响应示例，以下结论确定，不需要你推断或再次询问返回形状："
            +(plan.singleObject()
                ? "本轮已确定为单对象。零行 null、一行对象、多行明确报错，程序负责行数检查。"
                : "本轮已确定为数组映射。所有匹配行进入示例中的唯一行数组，零行为空数组；外层协议对象只是包装，保留原结构。多条员工或机构关系均正常返回。")
            +"你只需映射这些 SQL 输出字段："+plan.fields()+"。不得因 phone 非唯一或多机构再追问对象/列表；不要在计划中输出返回形状或脚本。";
    }

    /** Compiles data-only syntax; all business sample values are replaced with row lookups. */
    public static String compile(JsonNode context, List<String> outputFields) {
        Plan plan = plan(context);
        if (plan == null) return null;
        require(outputFields != null && outputFields.containsAll(plan.fields()), "EXAMPLE_RESPONSE_FIELDS",
            "SQL 输出字段必须覆盖响应示例中的全部业务字段，不能将缺失的业务字段保留为示例常量");
        return plan.script();
    }

    /** Fixed, user-safe explanation; never includes example text, parser messages or field values. */
    public static String unsupportedReason(JsonNode context) {
        try { plan(context); return null; }
        catch (ValidationFailure failure) { return failure.getMessage(); }
    }

    private static Plan plan(JsonNode context) {
        JsonNode encoded = context.path("examples").get("responseJson");
        if (encoded == null) return null;
        supported(encoded.isString() && !encoded.asString().isBlank(), "响应示例必须是非空 JSON 文本");
        supported(encoded.asString().getBytes(StandardCharsets.UTF_8).length <= 16_384, "响应示例不能超过 16 KiB");
        JsonNode response;
        try { response = EXAMPLE_JSON.readTree(encoded.asString()); }
        catch (RuntimeException failure) { throw unsupported("响应示例必须是有效 JSON，不能包含重复键或尾随内容"); }
        supported(response != null && (response.isArray() || response.isObject()), "响应示例必须是 JSON 对象或行数组");

        if (response.isObject() && !response.isEmpty()
                && response.properties().stream().noneMatch(entry -> entry.getValue().isContainer())) {
            var fields = List.copyOf(rowShape(response).keySet());
            return checkedPlan(fields, "def row = rows.singleOrNull()\nreturn row == null ? null : " + rowMapping(fields), response, true);
        }

        var arrays = new ArrayList<JsonNode>();
        inspectWrapper(response, 1, arrays);
        supported(arrays.size() == 1, "响应示例必须包含且只能包含一个行数组；多个数组需要先明确关联规则");
        JsonNode rows = arrays.getFirst();
        supported(!rows.isEmpty(), "响应示例行数组不能为空，请提供一个包含业务字段的示例对象");
        Map<String, String> shape = null;
        for (JsonNode row : rows) {
            Map<String, String> current = rowShape(row);
            if (shape == null) shape = current;
            else supported(shape.equals(current), "响应示例数组必须是平面同形标量对象，字段和类型须一致，不能含嵌套对象或数组");
        }
        var fields = List.copyOf(shape.keySet());
        return checkedPlan(fields, "return " + render(response, fields), rows.get(0), false);
    }

    private static Plan checkedPlan(List<String> fields, String script, JsonNode sampleRow, boolean singleObject) {
        supported(script.getBytes(StandardCharsets.UTF_8).length <= 16_384, "生成的返回脚本超过 16 KiB，请简化响应示例");
        try { GroovySyntaxValidator.validate(script); }
        catch (ValidationFailure failure) { throw unsupported("响应示例无法安全表示为受限 Groovy 返回脚本，请简化协议常量或嵌套结构"); }
        return new Plan(fields, script, sampleRow, singleObject);
    }

    private static void inspectWrapper(JsonNode node, int depth, List<JsonNode> arrays) {
        supported(depth <= 16, "响应示例最多嵌套 16 层");
        if (node.isArray()) {
            supported(depth < 16, "响应示例最多嵌套 16 层，数组中的行对象也计入层数");
            arrays.add(node);
            return;
        }
        supported(node.isObject() && !node.isEmpty(), "响应示例不能使用空对象推断业务字段");
        for (var entry : node.properties()) {
            safeKey(entry.getKey());
            JsonNode value = entry.getValue();
            if (value.isContainer()) inspectWrapper(value, depth + 1, arrays);
            else {
                supported(PROTOCOL_FIELDS.contains(entry.getKey()),
                    "响应示例数组外存在业务字段，不能将其示例值复制为常量；请明确该字段的查询或计算规则");
                scalar(value);
            }
        }
    }

    private static Map<String, String> rowShape(JsonNode row) {
        String reason = "响应示例数组必须是平面同形标量对象，字段和类型须一致，不能含嵌套对象或数组";
        supported(row.isObject() && !row.isEmpty(), reason);
        var shape = new LinkedHashMap<String, String>();
        for (var entry : row.properties()) {
            safeKey(entry.getKey());
            JsonNode value = entry.getValue();
            supported(!value.isContainer(), reason);
            shape.put(entry.getKey(), value.isNull() ? "null" : value.isString() ? "string" : value.isBoolean() ? "boolean" : "number");
        }
        return shape;
    }

    private static String render(JsonNode node, List<String> fields) {
        if (node.isArray()) {
            return "rows.collect { row -> " + rowMapping(fields) + " }";
        }
        if (node.isObject()) {
            var entries = new StringJoiner(", ", "[", "]");
            for (var entry : node.properties()) entries.add("'" + entry.getKey() + "':" + render(entry.getValue(), fields));
            return entries.toString();
        }
        return scalar(node);
    }

    private static String rowMapping(List<String> fields) {
        var mappings = new StringJoiner(", ", "[", "]");
        for (String field : fields) mappings.add("'" + field + "':row['" + field + "']");
        return mappings.toString();
    }

    private static String scalar(JsonNode value) {
        if (value.isNull()) return "null";
        if (value.isBoolean()) return value.asBoolean() ? "true" : "false";
        if (value.isIntegralNumber()) return value.bigIntegerValue().toString() + "G";
        if (value.isNumber()) {
            String decimal = value.decimalValue().toString();
            // Groovy's G suffix denotes BigInteger without a decimal point/exponent, BigDecimal otherwise.
            if (decimal.indexOf('.') < 0 && decimal.indexOf('E') < 0 && decimal.indexOf('e') < 0) decimal += ".0";
            return decimal + "G";
        }
        supported(value.isString(), "响应示例协议字段仅支持标量常量");
        String text = value.asString();
        supported(text.codePoints().noneMatch(c -> c == '\'' || c == '"' || c == '\\' || c == '@'
                || Character.isISOControl(c) || c == 0x2028 || c == 0x2029),
            "响应示例协议字符串含引号、反斜杠、控制字符或 @，当前受限 Groovy 无法安全表示，请简化协议文案");
        return "'" + text + "'";
    }

    private static void safeKey(String key) {
        supported(NAME.matcher(key).matches() && !FORBIDDEN_KEYS.contains(key),
            "响应示例包含不安全或不受支持的字段名，请使用安全的字母、数字和下划线标识符");
    }

    private static void supported(boolean condition, String reason) {
        if (!condition) throw unsupported(reason);
    }

    private static ValidationFailure unsupported(String reason) { return fail("RESPONSE_PLAN_UNSUPPORTED", reason); }
}
