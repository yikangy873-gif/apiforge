package com.lingye.server.sqlagent;

import com.lingye.server.contract.Param;
import com.lingye.server.RuleException;
import com.lingye.server.contract.Platform;
import com.lingye.server.engine.ParamBinder;
import com.lingye.server.engine.RequestPath;
import com.lingye.server.sql.ParameterPolicy;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import static com.lingye.server.sqlagent.AgentJson.*;

/** Lossless first-phase scalar mapping followed by the same static and binding rules as the workbench. */
final class AgentProposalMapper {
    private AgentProposalMapper() {}
    static ObjectNode validate(JsonNode task, JsonNode draft, SqlAgentService.Access access) {
        JsonNode result = task.path("result"), proposal = result.path("proposal");
        require("proposed".equals(result.path("status").asString()) && proposal.isObject() && bytes(result) <= 65536, "Agent 尚未返回受支持的完整提案");
        require(result.path("questions").isArray() && result.path("questions").isEmpty(), "提案仍有待澄清问题");
        fields(proposal, "sql", "parameters", "requestExample", "responseContract", "outputFields", "usedTables", "changeSummary");
        require(proposal.path("sql").isString() && !proposal.path("sql").asString().isBlank() && proposal.path("sql").asString().length() <= 100000, "SQL 必须为有界非空文本");
        String sql = proposal.path("sql").asString(), method = draft.path("method").asString();
        JsonNode parameters = proposal.path("parameters"), response = proposal.path("responseContract");
        require(parameters.isArray() && parameters.size() <= 100, "参数数量或结构不受支持");
        fields(response, "shape", "fields", "envelope");
        require(response.has("envelope"), "响应合同缺少 envelope");
        String responseScript="";
        if(!response.path("envelope").isNull()) {
            fields(response.path("envelope"), "json");
            JsonNode descriptor=parse(multilineText(response.path("envelope"),"json",16384).getBytes(StandardCharsets.UTF_8));
            fields(descriptor,"version","script");
            require(descriptor.size()==2 && "groovy-response.v1".equals(descriptor.path("version").asString()) && "array".equals(response.path("shape").asString()), "响应转换描述符不受支持");
            responseScript=multilineText(descriptor,"script",16384);
        }
        require(Set.of("rows", "array", "object").contains(response.path("shape").asString()), "响应形态不受支持");
        fields(proposal.path("requestExample"), "json");
        JsonNode exampleText = proposal.path("requestExample").path("json");
        require(exampleText.isString() && exampleText.asString().getBytes(StandardCharsets.UTF_8).length <= 16384, "请求示例必须为有界 JSON 对象文本");
        JsonNode example = parse(exampleText.asString().getBytes(StandardCharsets.UTF_8));
        @SuppressWarnings("unchecked") Map<String, Object> payload = JSON.convertValue(example, Map.class);
        List<Param> mapped = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>(), paths = new HashSet<>();
        for (JsonNode p : parameters) {
            fields(p, "name", "valueType", "required", "nullable", "requestPath", "itemType", "defaultValue");
            String name = text(p, "name", 63), type = text(p, "valueType", 20), path = text(p, "requestPath", 512);
            require(name.matches("[A-Za-z_][A-Za-z0-9_]{0,62}") && names.add(name), "参数名不合法或重复");
            require(Set.of("string", "integer", "number", "boolean").contains(type), "当前版本只支持无损映射 string/integer/number/boolean 参数");
            require(p.has("itemType") && p.path("itemType").isNull() && p.has("defaultValue"), "参数数组或缺失的默认值语义不受支持");
            require(p.path("required").isBoolean() && p.path("nullable").isBoolean(), "参数必须明确必填和空值语义");
            List<String> segments = RequestPath.validate(path, name);
            require(paths.add(path) && segments.stream().noneMatch(Set.of("__proto__", "prototype", "constructor")::contains), "参数取值路径不安全或重复");
            if ("GET".equals(method)) require(path.equals(name), "GET 仅支持与参数同名的顶层请求路径");
            String requestPath = "GET".equals(method) ? null : path;
            Object defaultValue = p.path("defaultValue").isNull() ? null : JSON.convertValue(p.path("defaultValue"), Object.class);
            Object exampleValue = RequestPath.resolve(payload, name, requestPath).value();
            Param param = new Param(name, name, type, p.path("required").asBoolean(), p.path("nullable").asBoolean(),
                    !p.path("defaultValue").isNull(), defaultValue, "", exampleValue, null, requestPath);
            ParamBinder.validateDefinition(param); mapped.add(param);
        }
        ParameterPolicy.validate(sql, method, mapped);
        ParamBinder.bind(mapped, payload);
        ObjectNode analysisInput = object().put("sql", sql).put("method", method); analysisInput.set("params", JSON.valueToTree(mapped));
        var analysis = access.analyze(analysisInput);
        require("valid".equals(analysis.status()) && analysis.statements().size() == 1 && "read".equals(analysis.statements().getFirst().kind()), "SQL 静态校验未通过或不是单条只读查询");
        require(names.equals(new LinkedHashSet<>(analysis.parameters())), "SQL 参数与配置必须一一对应");
        JsonNode fields = proposal.path("outputFields");
        require(fields.isArray() && !fields.isEmpty() && fields.size() <= 200 && response.path("fields").isArray() && response.path("fields").size() == fields.size(), "响应字段合同不一致");
        Set<String> outputs = new HashSet<>();
        List<String> ordered = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) {
            JsonNode field = fields.get(i);
            require(field.isString() && !field.asString().isBlank() && field.asString().length() <= 128 && outputs.add(field.asString())
                    && field.asString().equals(response.path("fields").get(i).path("name").asString()), "响应字段必须有效且与输出字段顺序一致");
            ordered.add(field.asString());
        }
        List<String> predicted = analysis.statements().getFirst().predictedColumns();
        require(predicted != null && predicted.equals(ordered), "本地静态分析无法确认提案的输出字段");
        ObjectNode patch = object().put("sql", sql).put("jsonExample", JSON.writerWithDefaultPrettyPrinter().writeValueAsString(example))
                .put("responseShape", response.path("shape").asString()).put("responseTemplate", "");
        if(!responseScript.isEmpty()) {
            com.lingye.server.transform.GroovyResponseTransform.validate(responseScript,outputs);
            patch.put("responseScript",responseScript).put("responseEncoding","structured");
        }
        if(responseScript.isEmpty() && !draft.path("responseScript").asString().isBlank()) patch.put("responseScript","");
        patch.set("params", JSON.valueToTree(mapped));
        ObjectNode out = object().put("canApply", true); out.set("configPatch", patch); out.set("outputFields", fields.deepCopy());
        out.putObject("validation").put("staticChecksPassed", true).put("runtimeVerified", false).put("scope", "current-workbench-draft-and-schema")
                .put("responseTemplateCleared", !draft.path("responseTemplate").asString().isEmpty());
        return out;
    }
    private static String multilineText(JsonNode node, String field, int limit) {
        JsonNode value=node.path(field);
        require(value.isString() && !value.asString().isBlank()
            && value.asString().getBytes(StandardCharsets.UTF_8).length<=limit
            && value.asString().chars().noneMatch(c -> c==127 || c<32 && c!='\n' && c!='\r' && c!='\t'),field+" 不合法");
        return value.asString();
    }
}
