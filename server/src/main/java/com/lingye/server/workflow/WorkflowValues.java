package com.lingye.server.workflow;

import com.lingye.server.RuleException;
import com.lingye.server.contract.ResponseBudget;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.*;

/** Typed, bounded JSON mapping. No SQL, reflection or script evaluation. */
public final class WorkflowValues {
    private static final ObjectMapper JSON = new ObjectMapper();
    private WorkflowValues() {}

    public static Object map(JsonNode spec, JsonNode context) {
        return map(spec,context,ResponseBudget.configured().capped(1024*1024,"maxResultBytes","映射结果超过 1 MiB"));
    }
    public static Object map(JsonNode spec, JsonNode context, ResponseBudget budget) { return map(spec,context,budget.counter()); }
    public static Object map(JsonNode spec, JsonNode context, ResponseBudget.Counter budget) { return map(spec,context,0,budget); }
    private static Object map(JsonNode spec, JsonNode context, int depth, ResponseBudget.Counter budget) {
        if(depth>32) throw RuleException.bad("映射最多 32 层");
        if(spec==null || spec.isNull()) {budget.charge(4);return null;}
        if(spec.isObject()) {
            if(spec.has("literal")) return copy(spec.get("literal"),depth,budget);
            if(spec.has("ref")) {
                JsonNode value=lookup(spec.path("ref").asString(),context);
                if(value.isMissingNode()) {
                    if(spec.has("default")) return copy(spec.get("default"),depth,budget);
                    throw RuleException.bad("映射字段不存在："+spec.path("ref").asString(),spec.path("ref").asString());
                }
                return copy(value,depth,budget);
            }
            budget.charge(2);
            Map<String,Object> result=new LinkedHashMap<>();
            for(var prop:spec.properties()) {
                if(!result.isEmpty())budget.charge(1);
                budget.string(prop.getKey());budget.charge(1);
                result.put(prop.getKey(),map(prop.getValue(),context,depth+1,budget));
            }
            return result;
        }
        if(spec.isArray()) {
            budget.charge(2);List<Object> result=new ArrayList<>();
            for(JsonNode item:spec) {if(!result.isEmpty())budget.charge(1);result.add(map(item,context,depth+1,budget));}
            return result;
        }
        return scalar(spec,budget);
    }
    /** Copies each referenced/literal container only after charging its JSON representation. */
    private static Object copy(JsonNode value,int depth,ResponseBudget.Counter budget) {
        if(depth>32)throw RuleException.bad("映射最多 32 层");
        if(value==null||value.isNull()||value.isMissingNode()){budget.charge(4);return null;}
        if(value.isObject()) {
            budget.charge(2);Map<String,Object> result=new LinkedHashMap<>();
            for(var prop:value.properties()) {
                if(!result.isEmpty())budget.charge(1);
                budget.string(prop.getKey());budget.charge(1);
                result.put(prop.getKey(),copy(prop.getValue(),depth+1,budget));
            }
            return result;
        }
        if(value.isArray()) {
            budget.charge(2);List<Object> result=new ArrayList<>();
            for(JsonNode item:value){if(!result.isEmpty())budget.charge(1);result.add(copy(item,depth+1,budget));}
            return result;
        }
        return scalar(value,budget);
    }
    private static Object scalar(JsonNode value,ResponseBudget.Counter budget) {
        if(value.isString()){String text=value.asString();budget.string(text);return text;}
        budget.check(JSON,value);
        return JSON.convertValue(value,Object.class);
    }
    public static JsonNode lookup(String path,JsonNode context) {
        if(!path.startsWith("/") || path.length()>512 || path.matches(".*~(?![01]).*")) throw RuleException.bad("映射路径必须是有效 JSON Pointer", "ref");
        return context.at(path);
    }
    public static boolean condition(JsonNode condition,JsonNode context) {
        return condition(condition,context,ResponseBudget.configured().capped(1024*1024,"maxResultBytes","条件映射超过 1 MiB"));
    }
    public static boolean condition(JsonNode condition,JsonNode context,ResponseBudget budget) {
        return condition(condition,context,0,budget.counter());
    }
    private static boolean condition(JsonNode c,JsonNode context,int depth,ResponseBudget.Counter budget) {
        if(depth>32) throw RuleException.bad("条件最多 32 层");
        String op=c.path("op").asString();
        if(op.equals("and") || op.equals("or")) {
            if(!c.path("conditions").isArray() || c.path("conditions").isEmpty()) throw RuleException.bad("组合条件不能为空");
            boolean result=op.equals("and");
            for(JsonNode part:c.path("conditions")) {boolean v=condition(part,context,depth+1,budget);result=op.equals("and")?result&&v:result||v;}
            return result;
        }
        if(op.equals("exists") || op.equals("notNull")) {
            JsonNode v=c.path("value");
            if(v.has("ref")) {var found=lookup(v.path("ref").asString(),context);return !found.isMissingNode() && (op.equals("exists") || !found.isNull());}
            return op.equals("exists") || map(v,context,budget)!=null;
        }
        Object left=map(c.path("left"),context,budget), right=map(c.path("right"),context,budget);
        boolean equal=left instanceof Number a && right instanceof Number b?new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString()))==0:Objects.equals(left,right);
        if(op.equals("eq")) return equal;
        if(op.equals("ne")) return !equal;
        int compared;
        if(left instanceof Number a && right instanceof Number b) compared=new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString()));
        else if(left instanceof String a && right instanceof String b) compared=a.compareTo(b);
        else throw RuleException.bad("大小比较要求两边都是数字或都是字符串");
        return switch(op){case "gt"->compared>0;case "gte"->compared>=0;case "lt"->compared<0;case "lte"->compared<=0;default->throw RuleException.bad("不支持的条件："+op);};
    }
    public static void validate(JsonNode spec,Set<String> previous,int depth) {
        if(depth>32) throw RuleException.bad("映射最多 32 层");
        if(spec==null) return;
        if(spec.isObject() && spec.has("literal")) return;
        if(spec.isObject() && spec.has("ref")) {
            if(!spec.path("ref").isString()) throw RuleException.bad("映射路径必须是字符串");
            String path=spec.path("ref").asString();
            lookup(path,JSON.createObjectNode());
            if(!(path.startsWith("/request/body/")||path.equals("/request/body")||path.startsWith("/request/query/")||path.startsWith("/request/headers/")||path.startsWith("/context/")||path.startsWith("/steps/"))) throw RuleException.bad("不支持的映射来源："+path);
            if(path.startsWith("/steps/")) {String[] parts=path.split("/",-1);if(parts.length<4||!previous.contains(parts[2]))throw RuleException.bad("步骤结果只能引用前序步骤："+path);}
        }
        if(spec.isObject()) for(var p:spec.properties()) validate(p.getValue(),previous,depth+1);
        if(spec.isArray()) for(JsonNode n:spec) validate(n,previous,depth+1);
    }
    public static void validateCondition(JsonNode c) {
        if(!c.isObject()) throw RuleException.bad("条件必须是对象");
        String op=c.path("op").asString();
        if(Set.of("and","or").contains(op)) {
            if(!c.path("conditions").isArray()||c.path("conditions").isEmpty()) throw RuleException.bad("组合条件不能为空");
            for(JsonNode item:c.path("conditions"))validateCondition(item);
        } else if(Set.of("exists","notNull").contains(op)) {if(!c.has("value"))throw RuleException.bad("条件缺少 value");}
        else if(Set.of("eq","ne","gt","gte","lt","lte").contains(op)){if(!c.has("left")||!c.has("right"))throw RuleException.bad("条件缺少左右值");}
        else throw RuleException.bad("不支持的条件："+op);
    }
}
