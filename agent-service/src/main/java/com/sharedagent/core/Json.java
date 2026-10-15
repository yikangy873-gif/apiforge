package com.sharedagent.core;

import com.sharedagent.security.ApiException;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.*;
import java.util.*;

public final class Json {
    public static final JsonMapper MAPPER = JsonMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private Json() {}
    public static ObjectNode object() { return MAPPER.createObjectNode(); }
    public static ObjectNode object(JsonNode n) {
        require(n != null && n.isObject(), "请求必须是 JSON 对象"); return (ObjectNode)n;
    }
    public static String text(JsonNode n, String key, int max) {
        JsonNode v=n.path(key);
        require(v.isString() && !v.asString().isBlank() && v.asString().length()<=max && v.asString().chars().noneMatch(c->c<32), key+" 必须是有效的非空字符串");
        return v.asString();
    }
    public static boolean bool(JsonNode n,String key) { require(n.path(key).isBoolean(),key+" 必须是布尔值"); return n.path(key).asBoolean(); }
    public static int integer(JsonNode n,String key,int min,int max) {
        JsonNode v=n.path(key); require(v.isIntegralNumber() && v.canConvertToInt() && v.asInt()>=min && v.asInt()<=max,key+" 超出允许范围");return v.asInt();
    }
    public static Set<String> strings(JsonNode n,String key,int max) {
        JsonNode a=n.path(key);require(a.isArray() && a.size()<=max,key+" 必须是有界数组");
        Set<String> r=new LinkedHashSet<>();
        for(JsonNode v:a) {require(v.isString()&&!v.asString().isBlank()&&v.asString().length()<=128&&v.asString().chars().noneMatch(c->c<32),key+" 包含无效值"); require(r.add(v.asString()),key+" 不得重复");}
        return r;
    }
    public static void fields(JsonNode n,String... allowed) {
        object(n);Set<String> keys=Set.of(allowed);
        for(String key:n.propertyNames())require(keys.contains(key),"包含不支持的字段");
    }
    public static void require(boolean condition,String message) {if(!condition)throw new ApiException(400,"INVALID_REQUEST",message);}
    public static void version(JsonNode request,JsonNode saved) {
        if(!request.path("version").isIntegralNumber() || request.path("version").asLong()!=saved.path("version").asLong())throw new ApiException(409,"VERSION_CONFLICT","配置已更新，请刷新后重试");
    }
    public static JsonNode canonical(JsonNode value) {
        if(value.isObject()){var r=object();new TreeSet<>(value.propertyNames()).forEach(k->r.set(k,canonical(value.get(k))));return r;}
        if(value.isArray()){var r=MAPPER.createArrayNode();value.forEach(v->r.add(canonical(v)));return r;}return value;
    }
    public static int bytes(JsonNode value){return value.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;}
}
