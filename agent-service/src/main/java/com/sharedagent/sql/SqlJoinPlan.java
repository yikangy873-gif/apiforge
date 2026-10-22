package com.sharedagent.sql;

import java.util.*;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import static com.sharedagent.sql.SqlProposalValidator.*;
import static com.sharedagent.sql.SqlQueryPlan.*;

/** Deterministic two/three-table INNER JOIN compiler; source tokens are lookup keys, never SQL. */
public final class SqlJoinPlan {
    private static final Pattern UNSUPPORTED = Pattern.compile("(?i)外连接|左连接|右连接|全连接|笛卡尔|聚合|统计|排序|倒序|升序|降序|分页|最新|最早|第一条|任取|任意一条|模糊|包含匹配|可选|不传|去重|删除|更新|插入|或者|无机构.{0,12}(?:保留|返回)|没有.{0,12}也.{0,8}(?:保留|返回)|\\b(left|right|full|outer|cross|group\\s+by|order\\s+by|limit|offset|like|distinct|delete|update|insert|or)\\b");
    private record Table(String token, String schema, String name) {}
    private record Source(String token, Table table, String name, JsonNode metadata, boolean unique) {}
    private record Catalog(SortedMap<String, Table> tables, SortedMap<String, Source> sources) {}
    private record Edge(Source left, Source right) {}
    private record Step(Source parent, Source child) {}
    private SqlJoinPlan() {}

    public static JsonNode schema(JsonNode context) {
        Catalog catalog = catalog(context);
        var fields = new ArrayList<String>();
        try { fields.addAll(SqlPlanResponse.fields(context)); } catch (ValidationFailure ignored) { /* compile returns a fixed scope question */ }
        if (fields.isEmpty()) fields.addAll(catalog.sources().values().stream().map(Source::name).distinct().sorted().toList());
        return object("status", enumeration(List.of("planned", "needs_clarification")),
            "questions", array(object("id", string(128), "text", string(2000)), 10),
            "table", sourceEnum(rootCandidates(context, catalog)),
            "joins", array(object("left", sourceEnum(catalog.sources().keySet()), "right", sourceEnum(catalog.sources().keySet())), 20),
            "fields", array(object("source", sourceEnum(catalog.sources().keySet()), "outputField", enumeration(fields)), 100),
            "filters", array(object("source", sourceEnum(catalog.sources().keySet()), "requestPath", sourceEnum(requestPaths(context).keySet())), 100));
    }

    public static String systemPrompt(JsonNode context) {
        return """
            你是 SQL Agent 的接口需求理解器。只输出 query-plan.v1 封闭关联查询计划 JSON，绝不生成 SQL、Groovy、脚本、表达式或常量值。
            当前支持 2–3 张已选真实表的 INNER JOIN。计划固定 status/questions/table/joins/fields/filters；joins 每项仅 left/right，fields 每项仅 source/outputField，filters 每项仅 source/requestPath。全部名称只选 Schema 枚举。
            source、left、right 是 schema.table.column 完整标记，仅供程序查找元数据；不能写表别名或表达式。table 是主表，必须拥有至少一个请求过滤，若枚举仅一个主表就使用该表。程序决定表别名、关联顺序、SQL 与返回脚本。
            关联条件仅支持同名、类型兼容的真实列，至少一端为单列主键或唯一列；全部选表必须由恰好 n-1 条关系连接为无环树。不允许自连接、重复边、断图、staff_id 与 org_id 等跨语义键。复合主键中的单个列不因此具有唯一性。
            对员工机构：staff.staff_id 关联 staff_org.staff_id，staff_org.org_id 关联 org.org_id；具体 schema/表/列必须来自本轮真实枚举，不能照抄不存在的表。INNER JOIN 不保留没有机构的员工，多机构与重复关系均保留所有匹配行。
            最新响应行示例中的全部键就是输出清单，按语义映射真实列。camelCase/snake_case 同名对应存在时，不得把 staffId 映射 org_id。最新请求 JSON 的每个标量默认必填非空精确等值过滤，多个条件 AND，保留原始路径及类型；不能漏掉参数、增加隐藏过滤、询问是否额外添加字段。示例值不进入计划。
            信息充分时 planned 且 questions=[]。外连接、聚合、排序、分页、模糊匹配、可选过滤、业务常量过滤、去重、OR、单对象取首行和多个结果数组暂不支持；这些需求或关系/字段对应不明时 needs_clarification，questions 有简短问题，joins/fields/filters=[]。不得偷偷改成当前可编译的其他语义。
            最新需求与示例优先，历史 SQL/脚本只作参考。不要 proposal、sql、script、joinType、aliases、Markdown 或嵌套 JSON 字符串；协议外壳由程序生成，不需要模型复述。
            """ + SqlExampleContract.requestTypeGuidance(context)+SqlPlanResponse.guidance(context);
    }

    static JsonNode compileChecked(JsonNode context, JsonNode plan) {
        if ("needs_clarification".equals(plan.path("status").asString())) {
            require(!plan.path("questions").isEmpty() && plan.path("joins").isEmpty() && plan.path("fields").isEmpty() && plan.path("filters").isEmpty(),
                "QUERY_PLAN_INVALID", "澄清计划必须仅包含问题，不得保留关联、字段或过滤条件");
            var result = base(context, "needs_clarification"); result.set("questions", plan.path("questions").deepCopy()); return result;
        }
        require(plan.path("questions").isEmpty(), "QUERY_PLAN_INVALID", "查询计划不得含未解决的问题");
        if (context.path("tables").size() < 2 || context.path("tables").size() > 3)
            return clarification(context, "当前关联查询仅支持 2–3 张已选表，请缩小本次查询范围");
        if (UNSUPPORTED.matcher(SqlRequirementText.querySemantics(context)).find())
            return clarification(context, "当前关联查询仅支持必填参数精确匹配和 INNER JOIN 全部匹配行；外连接、排序、分页、聚合、模糊或可选条件尚不支持");
        String reason = SqlPlanResponse.unsupportedReason(context);
        if (reason != null) return clarification(context, reason);
        var paths = requestPaths(context);
        if (paths.isEmpty() || paths.values().stream().anyMatch(JsonNode::isNull))
            return clarification(context, "请提供非空请求 JSON 标量，明确主表的必填精确查询条件");

        Catalog catalog = catalog(context);
        Table root = catalog.tables().get(plan.path("table").asString());
        require(root != null, "QUERY_PLAN_INVALID", "主表必须是本轮已选真实表");
        List<Edge> edges = edges(catalog, plan.path("joins"));
        List<Step> steps = tree(catalog, root, edges);
        var aliases = new LinkedHashMap<String, String>(); aliases.put(root.token(), "t0");
        for (Step step : steps) aliases.put(step.child().table().token(), "t" + aliases.size());

        var mappings = new TreeMap<String, Source>();
        for (var field : plan.path("fields")) {
            String name = field.path("outputField").asString(); Source source = source(catalog, field.path("source").asString());
            require(safeName(name) && mappings.putIfAbsent(name, source) == null, "QUERY_PLAN_INVALID", "输出字段必须安全且不能重复");
            obviousMapping(catalog, name, source);
        }
        require(!mappings.isEmpty(), "QUERY_PLAN_INVALID", "查询必须包含输出字段");
        List<String> ordered = SqlPlanResponse.fields(context);
        if (ordered.isEmpty()) ordered = List.copyOf(mappings.keySet());
        require(new HashSet<>(ordered).equals(mappings.keySet()), "QUERY_PLAN_INVALID", "计划必须完整映射响应行中的全部字段，不得遗漏或新增");
        JsonNode row = SqlPlanResponse.sampleRow(context);
        if (row != null) for (String name : ordered) {
            JsonNode value = row.path(name); String actual = outputType(mappings.get(name).metadata().path("type").asString()).valueType();
            if (!value.isNull() && !(value.isNumber() && Set.of("integer", "number").contains(actual)) && !scalarType(value).equals(actual))
                return clarification(context, "返回示例字段类型与所选数据库列不一致，请确认映射或调整示例；程序不会擅自转换业务值");
        }
        var filters = new LinkedHashMap<String, Source>();
        for (var filter : plan.path("filters")) {
            String path = filter.path("requestPath").asString(); Source source = source(catalog, filter.path("source").asString());
            require(paths.containsKey(path) && filters.putIfAbsent(path, source) == null, "QUERY_PLAN_INVALID", "过滤条件必须完整且唯一地绑定最新请求路径");
            obviousMapping(catalog, path.substring(path.lastIndexOf('.') + 1), source);
        }
        require(filters.keySet().equals(paths.keySet()), "QUERY_PLAN_INVALID", "所有请求参数必须绑定过滤条件，不能忽略输入");
        require(filters.values().stream().anyMatch(source -> source.table().equals(root)), "QUERY_PLAN_INVALID", "主表必须拥有至少一个请求过滤条件");

        var output = base(context, "proposed"); var proposal = output.putObject("proposal");
        var parameters = proposal.putArray("parameters");
        var response = proposal.putObject("responseContract").put("shape", "array"); var responseFields = response.putArray("fields");
        var outputFields = proposal.putArray("outputFields"); var projections = new ArrayList<String>();
        for (String name : ordered) {
            Source source = mappings.get(name); String raw = source.metadata().path("type").asString();
            projections.add(outputExpression(reference(source, aliases), raw) + " AS " + quote(name));
            outputFields.add(name); responseFields.addObject().put("name", name).put("valueType", outputType(raw).valueType());
        }
        var predicates = new ArrayList<String>(); var parameterNames = new HashSet<String>();
        for (var entry : paths.entrySet()) {
            String path = entry.getKey(), name = path.replace('.', '_'); Source source = filters.get(path);
            require(safeName(name) && parameterNames.add(name), "QUERY_PLAN_INVALID", "请求路径不能生成唯一安全参数名，请调整路径");
            String valueType = scalarType(entry.getValue()); DbType db = conditionType(source.name(), source.metadata().path("type").asString(), "查询条件");
            String bind = ":" + name;
            if (!valueType.equals(db.valueType())) {
                require(valueType.equals("string") || valueType.equals("integer") && db.valueType().equals("number"), "QUERY_PLAN_INVALID", "请求参数类型不能安全映射数据库列");
                bind = "CAST(" + bind + " AS pg_catalog." + db.cast() + ")";
            }
            parameters.addObject().put("name", name).put("valueType", valueType).put("requestPath", path).put("required", true).put("nullable", false).putNull("itemType").putNull("defaultValue");
            predicates.add(reference(source, aliases) + " = " + bind);
        }
        var sql = new StringBuilder("SELECT ").append(String.join(", ", projections)).append(" FROM ").append(tableSql(root)).append(" AS t0");
        for (Step step : steps) sql.append(" INNER JOIN ").append(tableSql(step.child().table())).append(" AS ").append(aliases.get(step.child().table().token()))
            .append(" ON ").append(reference(step.parent(), aliases)).append(" = ").append(reference(step.child(), aliases));
        proposal.put("sql", sql.append(" WHERE ").append(String.join(" AND ", predicates)).toString());
        proposal.putObject("requestExample").put("json", SqlExampleContract.parse(context).request().toString());
        String script = SqlPlanResponse.compile(context, ordered);
        if (script == null) response.putNull("envelope");
        else {
            require(context.path("supportsGroovyResponse").asBoolean(), "QUERY_PLAN_INVALID", "调用方不支持所需响应转换");
            response.putObject("envelope").put("json", JSON.createObjectNode().put("version", "groovy-response.v1").put("script", script).toString());
        }
        var used = proposal.putArray("usedTables");
        for (String token : aliases.keySet()) { Table table = catalog.tables().get(token); used.addObject().put("schema", table.schema()).put("name", table.name()); }
        proposal.putArray("changeSummary").add("依据真实关联键生成 INNER JOIN 和必填参数精确查询，保留全部匹配行")
            .add("查询字段：" + String.join("、", ordered)).add(SqlPlanResponse.isSingleObject(context) ? "保持单对象返回：零行返回 null，一行返回对象，多行明确报错" : script == null ? "返回关联查询行列表" : "按返回示例组装响应，匹配为空时返回空列表");
        return output;
    }

    private static Catalog catalog(JsonNode context) {
        var tables = new TreeMap<String, Table>(); var sources = new TreeMap<String, Source>();
        for (var metadata : context.path("tables")) {
            String schema = metadata.path("schema").asString(), name = metadata.path("name").asString();
            Table table = new Table(schema + "." + name, schema, name);
            require(tables.putIfAbsent(table.token(), table) == null, "QUERY_PLAN_INVALID", "选表标记必须唯一");
            int primaryCount = 0; for (var column : metadata.path("columns")) if (column.path("primaryKey").asBoolean()) primaryCount++;
            for (var column : metadata.path("columns")) {
                String columnName = column.path("name").asString(), token = table.token() + "." + columnName;
                boolean unique = column.path("unique").asBoolean() || primaryCount == 1 && column.path("primaryKey").asBoolean();
                require(sources.putIfAbsent(token, new Source(token, table, columnName, column, unique)) == null, "QUERY_PLAN_INVALID", "完整表列标记存在歧义，请调整选表");
            }
        }
        return new Catalog(tables, sources);
    }

    private static Collection<String> rootCandidates(JsonNode context, Catalog catalog) {
        var owners = new TreeSet<String>();
        for (String path : requestPaths(context).keySet()) {
            String leaf = path.substring(path.lastIndexOf('.') + 1);
            var matching = catalog.sources().values().stream().filter(source -> normalize(source.name()).equals(normalize(leaf))).map(source -> source.table().token()).distinct().toList();
            if (matching.size() == 1) owners.add(matching.getFirst());
        }
        return owners.size() == 1 ? owners : catalog.tables().keySet();
    }

    private static List<Edge> edges(Catalog catalog, JsonNode joins) {
        require(joins.size() == catalog.tables().size() - 1, "QUERY_PLAN_INVALID", "全部选表必须由恰好 n-1 条关系连为无环树");
        var edges = new ArrayList<Edge>(); var pairs = new HashSet<Set<String>>();
        for (var join : joins) {
            Source left = source(catalog, join.path("left").asString()), right = source(catalog, join.path("right").asString());
            require(!left.table().equals(right.table()), "QUERY_PLAN_INVALID", "关联不支持自连接");
            require(pairs.add(Set.of(left.table().token(), right.table().token())), "QUERY_PLAN_INVALID", "关联不允许重复表边或循环");
            require(left.name().equals(right.name()), "QUERY_PLAN_INVALID", "关联键必须为同名真实列，不能连接 staff_id 与 org_id 等不同业务键");
            require(compatible(left, right), "QUERY_PLAN_INVALID", "关联键数据库类型不兼容");
            require(left.unique() || right.unique(), "QUERY_PLAN_INVALID", "关联至少一端必须为单列主键或唯一列，复合主键单列不视为唯一");
            edges.add(new Edge(left, right));
        }
        return edges;
    }

    private static List<Step> tree(Catalog catalog, Table root, List<Edge> edges) {
        var visited = new HashSet<String>(); visited.add(root.token()); var steps = new ArrayList<Step>();
        while (visited.size() < catalog.tables().size()) {
            var candidates = new ArrayList<Step>();
            for (Edge edge : edges) {
                boolean left = visited.contains(edge.left().table().token()), right = visited.contains(edge.right().table().token());
                if (left != right) candidates.add(left ? new Step(edge.left(), edge.right()) : new Step(edge.right(), edge.left()));
            }
            require(!candidates.isEmpty(), "QUERY_PLAN_INVALID", "关联图未连通全部选表，不能生成不完整查询");
            candidates.sort(Comparator.comparing((Step step) -> step.child().table().token()).thenComparing(step -> step.parent().token()).thenComparing(step -> step.child().token()));
            Step next = candidates.getFirst(); visited.add(next.child().table().token()); steps.add(next);
        }
        return steps;
    }

    private static boolean compatible(Source left, Source right) {
        String a = conditionType(left.name(), left.metadata().path("type").asString(), "关联条件").valueType();
        String b = conditionType(right.name(), right.metadata().path("type").asString(), "关联条件").valueType();
        return a.equals(b) || Set.of("integer", "number").contains(a) && Set.of("integer", "number").contains(b);
    }

    private static void obviousMapping(Catalog catalog, String field, Source actual) {
        var candidates = catalog.sources().values().stream().filter(source -> normalize(source.name()).equals(normalize(field))).toList();
        require(candidates.isEmpty() || candidates.contains(actual), "QUERY_PLAN_INVALID", "字段名称已有明确对应列，不能映射到其他业务字段");
    }

    private static Source source(Catalog catalog, String token) {
        Source source = catalog.sources().get(token); require(source != null, "QUERY_PLAN_INVALID", "来源必须是本轮真实表列标记"); return source;
    }
    private static String tableSql(Table table) { return quote(table.schema()) + "." + quote(table.name()); }
    private static String reference(Source source, Map<String, String> aliases) { return aliases.get(source.table().token()) + "." + quote(source.name()); }
    private static ObjectNode sourceEnum(Collection<String> values) {
        var schema = string(512); var choices = schema.putArray("enum"); if (values.isEmpty()) choices.add(""); else values.forEach(choices::add); return schema;
    }
}
