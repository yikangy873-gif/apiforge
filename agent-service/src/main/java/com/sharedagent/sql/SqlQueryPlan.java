package com.sharedagent.sql;

import com.sharedagent.model.ModelException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.*;
import java.util.*;
import java.util.regex.Pattern;
import static com.sharedagent.sql.SqlProposalValidator.*;

/** Closed, model-facing intent plan. All executable text is emitted by this compiler. */
public final class SqlQueryPlan {
    public static final String MODE="query-plan.v1";
    private static final Pattern IDENTIFIER=Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
    private static final Set<String> RESERVED=Set.of("class","metaClass","binding","owner","delegate","thisObject","__proto__","prototype","constructor");
    private static final Pattern COMPLEX=Pattern.compile("(?i)关联|聚合|统计|排序|倒序|升序|降序|分页|最新|最早|第一条|任取|任意一条|模糊|包含匹配|可选|不传|去重|删除|更新|插入|或者|\\b(join|group\\s+by|order\\s+by|limit|offset|like|distinct|delete|update|insert|or)\\b");
    private SqlQueryPlan() {}
    public static boolean requested(JsonNode c){return MODE.equals(c.path("generationMode").asString());}

    /** Caller-owned constraints that can be resolved before a model call or plan Schema check. */
    public static JsonNode preflight(JsonNode c) {
        return preflight(c, null);
    }

    public static JsonNode preflight(JsonNode c, JsonNode clarifications) {
        JsonNode scope=scopeCheck(c);if(scope!=null)return scope;
        if(SqlPlanResponse.isSingleObject(c) && (clarifications==null || clarifications.isEmpty() || clarifications.isMissingNode())) {
            var columns=new HashSet<String>();
            for(var table:c.path("tables"))for(var column:table.path("columns"))columns.add(normalize(column.path("name").asString()));
            // A user-named alias needs semantic interpretation, not a same-name-column rejection.
            String requirements=c.path("requirements").toString();
            var missing=SqlPlanResponse.fields(c).stream().filter(name->!columns.contains(normalize(name)))
                .filter(name->!Pattern.compile("(?<![A-Za-z0-9_])"+Pattern.quote(name)+"(?![A-Za-z0-9_])").matcher(requirements).find()).toList();
            if(!missing.isEmpty())return clarification(c,"当前选表缺少响应字段的明确对应列，请补选所需表，或说明这些返回字段应映射到哪个已有列："+String.join("、",missing));
        }
        return null;
    }

    private static JsonNode scopeCheck(JsonNode c) {
        String unsupported=SqlPlanResponse.unsupportedReason(c);
        if(unsupported!=null)return clarification(c,unsupported);
        if(c.path("tables").size()>3)return clarification(c,"当前查询计划最多支持三张已选表，请缩小本次查询范围");
        if(SqlPlanResponse.isSingleObject(c)) {
            if(!c.path("supportsSingleObjectResponse").asBoolean())
                return clarification(c,"调用方尚未支持单对象返回的行数检查，请更新调用方后重新生成；不能将对象擅自改为列表");
        }
        return null;
    }

    public static JsonNode schema(JsonNode c) {
        if(c.path("tables").size()>1)return SqlJoinPlan.schema(c);
        var tables=new ArrayList<String>();var columns=new LinkedHashSet<String>();
        for(var t:c.path("tables")){tables.add(t.path("schema").asString()+"."+t.path("name").asString());for(var col:t.path("columns"))columns.add(col.path("name").asString());}
        List<String> fields;
        try{fields=SqlPlanResponse.fields(c);}catch(ValidationFailure e){fields=List.of();}
        if(fields.isEmpty())fields=new ArrayList<>(columns);
        var paths=requestPaths(c);
        return object("status",enumeration(List.of("planned","needs_clarification")),
            "questions",array(object("id",string(128),"text",string(2000)),10),
            "table",enumeration(tables),
            "fields",array(object("column",enumeration(columns),"outputField",enumeration(fields)),100),
            "filters",array(object("column",enumeration(columns),"requestPath",enumeration(paths.keySet())),100));
    }
    public static String systemPrompt(JsonNode c) {
        if(c.path("tables").size()>1)return SqlJoinPlan.systemPrompt(c);
        return """
            你是 SQL Agent 的接口需求理解器。只输出 query-plan.v1 查询计划 JSON，绝不生成 SQL、Groovy、脚本或表达式。
            当前编译器仅支持：一张已选表，所有请求标量作为必填非空的精确等值过滤（多个条件 AND），查询全部匹配行，字段逐一映射到响应示例的平面对象或唯一行数组。程序负责生成 SQL、参数、响应外壳和脚本。
            table 使用选表 schema.name；fields 的 column 是真实列名，outputField 是返回行字段名；filters 的 column 对应真实列，requestPath 是最新请求示例的完整路径。只选择枚举中的值，每个输出字段和请求路径恰好一次。请求值不是查询计划的一部分，不能复制员工样例值。
            字段命名从 camelCase 到 snake_case 的唯一对应由元数据确认，不借示例创造列。名称不一致且业务对应不明确时追问。
            本模式已有确定约定：最新响应 JSON 的平面对象字段，或唯一行数组内的记录字段，就是完整且唯一的输出字段清单，不是需要用户再确认的建议；不额外返回其他列。最新请求 JSON 的每个标量字段默认按同名列（允许 camelCase/snake_case 对应）必填精确等值匹配，查询全部匹配行；除非用户明确指定其他语义，不询问是否需要精确匹配、不询问是否要添加 state 等隐藏条件。用户说“根据出参入参生成SQL”即授权使用这些示例约定，不因文字简短而重复确认。
            最新用户需求和示例优先，历史 SQL/参数/脚本只作参考，不复制历史代码或旧返回结构。对话中用户的明确澄清答案可以补全需求，但不能扩展编译器支持范围。
            只在需求完整且属于支持范围时 status=planned、questions=[]。JOIN、聚合、排序、分页、模糊匹配、可选条件、业务常量过滤、单对象取首行、OR、多个数组等不能表达的需求，必须 status=needs_clarification、fields=[]、filters=[]，用 questions 的 id/text 说明限制或需要确认的映射，不能偷偷简化需求。
            响应只含 status/questions/table/fields/filters。不要 requirements、proposal、sql、script、requestExample、Markdown、解释前后缀或嵌套 JSON 字符串。协议常量和返回结构由程序从原始响应示例复制并检查，你无需重新描述它们。
            """+SqlExampleContract.requestTypeGuidance(c)+SqlPlanResponse.guidance(c);
    }

    public static JsonNode compile(JsonNode c,JsonNode plan) {
        JsonNode preliminary=scopeCheck(c);if(preliminary!=null)return preliminary;
        try { SqlOutputContract.check(plan,schema(c)); }
        catch(ValidationFailure e){throw new ModelException("MODEL_OUTPUT_INVALID","QUERY_PLAN_SCHEMA: return only the closed query-plan fields with values from the provided schema.");}
        try { return c.path("tables").size()>1?SqlJoinPlan.compileChecked(c,plan):compileChecked(c,plan); }
        catch(ValidationFailure e){throw new ModelException("QUERY_PLAN_INVALID",e.getMessage());}
    }
    private static JsonNode compileChecked(JsonNode c,JsonNode plan) {
        if("needs_clarification".equals(plan.path("status").asString())) {
            require(!plan.path("questions").isEmpty()&&plan.path("fields").isEmpty()&&plan.path("filters").isEmpty(),"QUERY_PLAN_INVALID","澄清计划必须只包含问题，不得同时声明查询字段或过滤条件");
            var out=base(c,"needs_clarification");out.set("questions",plan.path("questions").deepCopy());return out;
        }
        require(plan.path("questions").isEmpty(),"QUERY_PLAN_INVALID","查询计划不得含未解决的问题");
        if(c.path("tables").size()!=1)return clarification(c,"当前程序生成仅支持单表查询，请只保留本次查询的一张表；关联查询尚未支持。");
        String logic=SqlRequirementText.querySemantics(c);
        if(COMPLEX.matcher(logic).find())return clarification(c,"当前程序生成支持单表必填参数精确查询并返回全部匹配行。排序、分页、模糊查询、可选条件和关联等暂不支持，请调整需求。");
        String unsupported=SqlPlanResponse.unsupportedReason(c);
        if(unsupported!=null)return clarification(c,unsupported);
        var paths=requestPaths(c);
        if(paths.isEmpty())return clarification(c,"请提供请求 JSON，明确本次精确查询需要绑定的参数。");
        if(paths.values().stream().anyMatch(JsonNode::isNull))return clarification(c,"请求示例含 null，无法确定参数类型及空值查询规则；请提供非空的必填参数示例。");
        var table=c.path("tables").get(0);
        require((table.path("schema").asString()+"."+table.path("name").asString()).equals(plan.path("table").asString()),"QUERY_PLAN_INVALID","计划表必须是本轮唯一已选表");
        var columns=new LinkedHashMap<String,JsonNode>();for(var column:table.path("columns"))columns.put(column.path("name").asString(),column);
        var byField=new LinkedHashMap<String,String>();
        for(var field:plan.path("fields")) {
            String name=field.path("outputField").asString(),col=field.path("column").asString();
            require(safeName(name)&&columns.containsKey(col),"QUERY_PLAN_INVALID","输出字段必须是安全名称并映射真实列");
            require(byField.putIfAbsent(name,col)==null,"QUERY_PLAN_INVALID","输出字段不能重复");
            checkObviousMapping(columns.keySet(),name,col);
        }
        require(!byField.isEmpty(),"QUERY_PLAN_INVALID","查询计划必须包含输出字段");
        List<String> ordered=SqlPlanResponse.fields(c);
        if(ordered.isEmpty())ordered=new ArrayList<>(byField.keySet());
        require(new HashSet<>(ordered).equals(byField.keySet()),"QUERY_PLAN_INVALID","计划必须完整映射响应行的全部字段，不得遗漏或新增");
        var sample=SqlPlanResponse.sampleRow(c);
        if(sample!=null)for(String name:ordered) {
            var value=sample.path(name);String actual=outputType(columns.get(byField.get(name)).path("type").asString()).valueType();
            if(!value.isNull() && !(value.isNumber() && Set.of("integer","number").contains(actual)) && !scalarType(value).equals(actual))
                return clarification(c,"返回示例的字段类型与所选数据库列类型不一致，请确认字段映射或调整返回示例；程序不会擅自转换业务值。");
        }
        var out=base(c,"proposed");var p=out.putObject("proposal");
        var parameters=p.putArray("parameters");var response=p.putObject("responseContract").put("shape","array");var fields=response.putArray("fields");var outputFields=p.putArray("outputFields");
        var projections=new ArrayList<String>();
        for(String name:ordered){String col=byField.get(name),raw=columns.get(col).path("type").asString();projections.add(outputExpression(quote(col),raw)+" AS "+quote(name));outputFields.add(name);fields.addObject().put("name",name).put("valueType",outputType(raw).valueType());}
        var filters=new LinkedHashMap<String,String>();
        for(var filter:plan.path("filters")){
            String path=filter.path("requestPath").asString(),col=filter.path("column").asString();
            require(paths.containsKey(path)&&columns.containsKey(col),"QUERY_PLAN_INVALID","过滤条件必须绑定最新请求路径与真实列");
            require(filters.putIfAbsent(path,col)==null,"QUERY_PLAN_INVALID","请求路径不得重复绑定");
            checkObviousMapping(columns.keySet(),path.substring(path.lastIndexOf('.')+1),col);
        }
        require(filters.keySet().equals(paths.keySet()),"QUERY_PLAN_INVALID","所有请求参数都必须绑定过滤条件，不能忽略输入而扩大查询");
        var predicates=new ArrayList<String>();var names=new HashSet<String>();
        for(var entry:paths.entrySet()){
            String path=entry.getKey(),col=filters.get(path),name=path.replace('.','_');
            require(safeName(name)&&names.add(name),"QUERY_PLAN_INVALID","请求路径不能生成唯一安全参数名，请调整路径");
            String valueType=scalarType(entry.getValue());DbType db=conditionType(col,columns.get(col).path("type").asString(),"查询条件");
            String bind=":"+name;
            if(!db.valueType().equals(valueType)) {
                require(valueType.equals("string")||valueType.equals("integer")&&db.valueType().equals("number"),"QUERY_PLAN_INVALID","请求参数类型不能安全映射数据库列，请明确类型");
                bind="CAST("+bind+" AS pg_catalog."+db.cast()+")";
            }
            var parameter=parameters.addObject().put("name",name).put("valueType",valueType).put("required",true).put("nullable",false).put("requestPath",path);parameter.putNull("itemType").putNull("defaultValue");
            predicates.add(quote(col)+" = "+bind);
        }
        p.put("sql","SELECT "+String.join(", ",projections)+" FROM "+quote(table.path("schema").asString())+"."+quote(table.path("name").asString())+" WHERE "+String.join(" AND ",predicates));
        p.putObject("requestExample").put("json",SqlExampleContract.parse(c).request().toString());
        String script=SqlPlanResponse.compile(c,ordered);
        if(script==null)response.putNull("envelope");
        else {require(c.path("supportsGroovyResponse").asBoolean(),"QUERY_PLAN_INVALID","调用方不支持所需响应转换");response.putObject("envelope").put("json",JSON.createObjectNode().put("version","groovy-response.v1").put("script",script).toString());}
        p.putArray("usedTables").addObject().put("schema",table.path("schema").asString()).put("name",table.path("name").asString());
        p.putArray("changeSummary").add("依据已选表与最新示例生成参数化精确查询，保留所有匹配行").add("查询字段："+String.join("、",ordered)).add(SqlPlanResponse.isSingleObject(c)?"保持单对象返回：零行返回 null，一行返回对象，多行明确报错":script==null?"返回查询行列表":"按返回示例组装响应，匹配为空时返回空列表");
        return out;
    }
    private static void checkObviousMapping(Set<String> columns,String name,String actual) {
        var matches=columns.stream().filter(col->normalize(col).equals(normalize(name))).toList();
        require(matches.size()!=1||matches.getFirst().equals(actual),"QUERY_PLAN_INVALID","字段名称有唯一明确对应列，计划不得错配到其他列");
    }
    static String normalize(String name){return name.replace("_","").toLowerCase(Locale.ROOT);}
    static boolean safeName(String name){return IDENTIFIER.matcher(name).matches()&&!RESERVED.contains(name);}
    static String quote(String name){return "\""+name.replace("\"","\"\"")+"\"";}
    record DbType(String valueType,String cast){}
    static DbType type(String raw){
        String t=raw.toLowerCase(Locale.ROOT).trim().replaceFirst("^pg_catalog\\.","");
        return switch(t){
            case "bigint","int8","bigserial" -> new DbType("integer","int8");
            case "integer","int","int4","serial" -> new DbType("integer","int4");
            case "smallint","int2","smallserial" -> new DbType("integer","int2");
            case "boolean","bool" -> new DbType("boolean","bool");
            case "date" -> new DbType("date","date");
            case "timestamp","timestamp without time zone" -> new DbType("datetime","timestamp");
            case "uuid" -> new DbType("uuid","uuid");
            default -> {
                // information_schema 常带精度，如 timestamp(6) without time zone；与 timestamp 同类
                if(t.matches("timestamp\\(\\d\\)(?: without time zone)?"))yield new DbType("datetime","timestamp");
                if(t.matches("(?:text|varchar|character varying|character|char|bpchar)(?:\\(\\d+\\))?"))yield new DbType("string","text");
                if(t.matches("(?:numeric|decimal)(?:\\(\\d+,\\s*0\\))"))yield new DbType("integer","numeric");
                if(t.matches("(?:numeric|decimal)(?:\\(\\d+(?:,\\s*\\d+)?\\))?"))yield new DbType("number","numeric");
                throw fail("QUERY_PLAN_INVALID","数据库列类型不在当前确定性编译支持范围内");
            }
        };
    }
    /** 列类型能否被编译器精确识别。 */
    static boolean supported(String raw){try{type(raw);return true;}catch(ValidationFailure e){return false;}}
    /** 输出列：识别不了的类型（如 timestamptz、json、数组）整体按文本返回，查询照常生成。 */
    static DbType outputType(String raw){return supported(raw)?type(raw):new DbType("string","text");}
    static String outputExpression(String reference,String raw){return supported(raw)?reference:"CAST("+reference+" AS pg_catalog.text)";}
    /** 作为查询或关联条件的列必须能精确比较；识别不了的类型点名列和类型，便于用户换字段。 */
    static DbType conditionType(String column,String raw,String usage){
        if(!supported(raw))throw fail("QUERY_PLAN_INVALID","列 "+column+"（类型 "+raw+"）暂不支持作为"+usage+"，请换一个字段");
        return type(raw);
    }
    static String scalarType(JsonNode n){return n.isString()?"string":n.isIntegralNumber()?"integer":n.isNumber()?"number":n.isBoolean()?"boolean":"null";}
    static Map<String,JsonNode> requestPaths(JsonNode c){var request=SqlExampleContract.parse(c).request();return request==null?new LinkedHashMap<>():SqlExampleContract.requestPaths(request,"",new LinkedHashMap<>());}
    static ObjectNode base(JsonNode c,String status){var out=JSON.createObjectNode().put("status",status);out.putArray("questions");out.putArray("assumptions");out.putNull("proposal");var req=out.putObject("requirements");req.put("businessLogic",c.path("requirements").path("businessLogic").asString());for(String key:List.of("inputs","outputs"))req.set(key,c.path("requirements").path(key).deepCopy());req.set("relations",c.path("relations").deepCopy());return out;}
    static JsonNode clarification(JsonNode c,String text){var out=base(c,"needs_clarification");out.withArray("questions").addObject().put("id","query_plan_scope").put("text",text);return out;}
    static ObjectNode object(Object... pairs){var n=JSON.createObjectNode().put("type","object").put("additionalProperties",false);var props=n.putObject("properties");var required=n.putArray("required");for(int i=0;i<pairs.length;i+=2){props.set((String)pairs[i],(JsonNode)pairs[i+1]);required.add((String)pairs[i]);}return n;}
    static ObjectNode string(int max){return JSON.createObjectNode().put("type","string").put("maxLength",max);}
    static ObjectNode enumeration(Collection<String> values){var n=string(256);var e=n.putArray("enum");if(values.isEmpty())e.add("");else values.forEach(e::add);return n;}
    static ObjectNode array(JsonNode item,int max){var n=JSON.createObjectNode().put("type","array").put("maxItems",max);n.set("items",item);return n;}
}
