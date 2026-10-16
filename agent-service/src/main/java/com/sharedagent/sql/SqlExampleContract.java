package com.sharedagent.sql;

import static com.sharedagent.sql.SqlProposalValidator.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Parses user examples as bounded data; never interprets their strings as SQL or instructions. */
public final class SqlExampleContract {
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
    private static final JsonMapper EXAMPLE_JSON = JsonMapper.builder()
        .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
        .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    public record Examples(JsonNode request, JsonNode response) {}
    public static final String SHAPE_QUESTION_ID = "response_shape_array";
    public static final String SHAPE_QUESTION_TEXT = "响应示例是单个对象。是否允许返回所有匹配行？请选择“返回列表”，或选择“保留对象”并说明单行选择规则。";
    private SqlExampleContract() {}

    public static Examples parse(JsonNode context) {
        JsonNode examples = context.get("examples");
        if (examples == null) return new Examples(null, null);
        closed(examples, "examples", Set.of("requestJson", "responseJson"));
        JsonNode request = examples.has("requestJson") ? parseJson(examples.get("requestJson"), "examples.requestJson") : null;
        JsonNode response = examples.has("responseJson") ? parseJson(examples.get("responseJson"), "examples.responseJson") : null;
        if (request != null) {
            require(request.isObject(), "EXAMPLE_REQUEST", "请求示例必须是 JSON 对象");
            requestPaths(request, "", new LinkedHashMap<>());
        }
        if (response != null) {
            require(response.isObject() || response.isArray() && !response.isEmpty(), "EXAMPLE_RESPONSE", "响应示例必须是对象或非空的同结构对象数组");
            if (response.isObject()) responseFields(response);
            else {
                Map<String, String> fields = null;
                for (JsonNode item : response) {
                    Map<String, String> current = responseFields(item);
                    if (fields == null) fields = current;
                    else require(fields.equals(current), "EXAMPLE_RESPONSE", "响应示例数组中的对象必须有相同字段和标量类型，不能混合结构");
                }
            }
        }
        return new Examples(request, response);
    }

    /** Types only: never includes example values or rewrites the historical draft. */
    public static String requestTypeGuidance(JsonNode context) {
        JsonNode request=parse(context).request();
        if(request==null)return "";
        var contract=JSON.createArrayNode();
        requestPaths(request,"",new LinkedHashMap<>()).forEach((path,value)->{
            var field=contract.addObject().put("requestPath",path);
            if(value.isNull())field.put("jsonType","null").put("requiresNullable",true);
            else field.put("valueType",exampleType(value));
        });
        return "\n本轮请求类型合同 requestExampleContract（服务端从最新请求示例推导，不含示例值）："+contract
            +"\n生成 parameters.valueType 和 requestExample.json 必须遵守上述最新类型；currentParameters/currentSql/previousProposal 是旧草稿参考，类型冲突时应更新生成配置，不能沿用旧类型。整数示例用 integer，带引号的数字用 string；不要要求用户改成旧类型。null 仅确定 nullable，不推断其业务类型。最新需求与请求示例若明确冲突，先追问确认。";
    }

    static void validatePrevious(JsonNode context) {
        if (!context.has("previousProposal")) return;
        JsonNode previous = context.path("previousProposal");
        closed(previous, "previousProposal", Set.of("requirements", "assumptions", "proposal"));
        require(previous.size() == 3 && previous.path("proposal").isObject(), "CONTEXT_INVALID", "previousProposal 必须只包含完整的 requirements、assumptions 和 proposal");
        ObjectNode output = JSON.createObjectNode().put("status", "proposed");
        output.putArray("questions");
        previous.properties().forEach(e -> output.set(e.getKey(), e.getValue()));
        SqlOutputContract.check(output);
    }

    static void validateShapeMarker(JsonNode context) {
        if (!context.has("confirmedResponseShape")) return;
        String marker = context.path("confirmedResponseShape").asString();
        Examples examples = parse(context);
        require(Set.of("array", "rows").contains(marker) && examples.response() != null && examples.response().isObject()
            && marker.equals(context.path("previousProposal").path("proposal").path("responseContract").path("shape").asString()),
            "CONTEXT_INVALID", "confirmedResponseShape 仅允许接入后端从相同响应示例的已验证历史提案继承 array 或 rows");
    }

    static void validateQuestion(JsonNode question) {
        if (SHAPE_QUESTION_ID.equals(question.path("id").asString()))
            require(SHAPE_QUESTION_TEXT.equals(question.path("text").asString()), "OUTPUT_CONTRACT", "响应形状确认必须使用固定的明确问题文本：" + SHAPE_QUESTION_TEXT);
    }

    static void validateProposal(JsonNode context, JsonNode proposal, JsonNode clarifications) {
        Examples examples = parse(context);
        if (examples.request() != null) {
            Map<String, JsonNode> paths = requestPaths(examples.request(), "", new LinkedHashMap<>());
            for (JsonNode parameter : proposal.path("parameters")) {
                String path = parameter.path("requestPath").asString();
                JsonNode value = paths.get(path);
                require(value != null, "EXAMPLE_PARAMETER_PATH", "生成参数路径 " + path + " 不存在于用户请求示例；请保留原始路径或追问");
                require(value.isNull() ? parameter.path("nullable").asBoolean() : matchesType(value, parameter.path("valueType").asString()),
                    "EXAMPLE_PARAMETER_TYPE", "参数路径 " + path + "：用户请求示例 JSON 类型=" + exampleType(value)
                        + "，生成 valueType=" + parameter.path("valueType").asString()
                        + "，nullable=" + parameter.path("nullable").asBoolean()
                        + "。本轮应使用 " + (value.isNull() ? "nullable=true" : "valueType=" + exampleType(value))
                        + "。保留请求示例的原始类型；数字字符串仍为 string，不得按数据库列或响应示例改成 integer/number。null 要求 nullable=true。同步修正 parameters 和 requestExample.json；根据列类型在 SQL 中使用允许的参数 CAST 适配，禁止修改用户输入类型；出参有歧义时再澄清。");
            }
        }
        if (examples.response() != null && proposal.path("responseContract").path("envelope").isNull()) {
            JsonNode row = examples.response().isObject() ? examples.response() : examples.response().get(0);
            require(new HashSet<>(row.propertyNames()).equals(new HashSet<>(strings(proposal.path("outputFields")))),
                "EXAMPLE_RESPONSE_FIELDS", "用户响应示例字段必须与 SQL 输出别名及 responseContract.fields 完全一致");
            boolean object = proposal.path("responseContract").path("shape").asString().equals("object");
            boolean confirmed = context.has("confirmedResponseShape");
            for (JsonNode pair : clarifications) {
                JsonNode question = pair.path("question");
                if (SHAPE_QUESTION_ID.equals(question.path("id").asString()) && SHAPE_QUESTION_TEXT.equals(question.path("text").asString()))
                    confirmed = Set.of("返回列表", "confirm_array").contains(pair.path("answer").asString().trim());
            }
            require(examples.response().isObject() ? object || confirmed : !object,
                "EXAMPLE_RESPONSE_SHAPE", "不能静默改变响应示例的对象/列表形状；对象改为列表须先提出 response_shape_array 问题并取得明确确认");
        }
    }

    private static String exampleType(JsonNode value) {
        if(value.isNull())return "null";
        if(value.isString())return "string";
        if(value.isBoolean())return "boolean";
        if(value.isIntegralNumber())return "integer";
        if(value.isNumber())return "number";
        if(value.isArray())return "array";
        return "object";
    }

    private static JsonNode parseJson(JsonNode value, String label) {
        require(value.isString() && !value.asString().isBlank(), "EXAMPLE_INVALID", label + " 必须是非空 JSON 字符串；未提供时请省略字段");
        require(value.asString().getBytes(StandardCharsets.UTF_8).length <= 16_384, "EXAMPLE_LIMIT", label + " 不能超过 16 KiB UTF-8");
        try {
            JsonNode parsed = EXAMPLE_JSON.readTree(value.asString());
            depth(parsed, 1);
            return parsed;
        } catch (ValidationFailure e) { throw e; }
        catch (RuntimeException e) { throw fail("EXAMPLE_INVALID", label + " 必须是有效 JSON，不能包含重复键或尾随内容"); }
    }

    private static void depth(JsonNode value, int depth) {
        if (!value.isContainer()) return;
        require(depth <= 16, "EXAMPLE_LIMIT", "JSON 示例最多嵌套 16 层");
        if (value.isObject()) for (var entry : value.properties()) {
            require(!RESERVED_PATHS.contains(entry.getKey()), "EXAMPLE_PATH", "JSON 示例包含不安全的字段名 " + entry.getKey());
            depth(entry.getValue(), depth + 1);
        } else if (value.isArray()) for (JsonNode child : value) depth(child, depth + 1);
    }

    static Map<String, JsonNode> requestPaths(JsonNode node, String prefix, Map<String, JsonNode> paths) {
        for (var entry : node.properties()) {
            String key = entry.getKey(), path = prefix.isEmpty() ? key : prefix + "." + key;
            require(SEGMENT.matcher(key).matches() && !RESERVED_PATHS.contains(key) && path.length() <= 512, "EXAMPLE_PATH", "请求示例字段必须是安全的点分对象路径：" + path);
            JsonNode value = entry.getValue();
            require(!value.isArray(), "EXAMPLE_REQUEST", "请求示例路径 " + path + " 使用数组；当前仅支持标量参数");
            if (value.isObject()) requestPaths(value, path, paths);
            else paths.put(path, value);
        }
        return paths;
    }

    private static Map<String, String> responseFields(JsonNode row) {
        require(row.isObject(), "EXAMPLE_RESPONSE", "响应示例数组只能包含同结构对象，不能混入标量或数组");
        Map<String, String> fields = new LinkedHashMap<>();
        for (var entry : row.properties()) {
            String key = entry.getKey();
            require(!key.isBlank() && key.length() <= 128 && key.chars().noneMatch(c -> c < 32 || c == 127) && !key.contains(".") && !RESERVED_PATHS.contains(key), "EXAMPLE_PATH", "响应示例包含不支持的字段名");
            JsonNode value = entry.getValue();
            if(value.isObject()) responseFields(value);
            if(value.isArray()) for(JsonNode item:value) if(item.isObject()) responseFields(item);
            fields.put(key, value.isObject() ? "object" : value.isArray() ? "array" : scalarKind(value));
        }
        return fields;
    }
    private static String scalarKind(JsonNode value) {
        return value.isNull() ? "null" : value.isNumber() ? "number" : value.isString() ? "string" : "boolean";
    }
    private static void closed(JsonNode value, String label, Set<String> allowed) {
        require(value.isObject(), "CONTEXT_INVALID", label + " 必须为对象");
        for (String field : value.propertyNames()) require(allowed.contains(field), "CONTEXT_INVALID", label + " 含未知字段 " + field);
    }
}
