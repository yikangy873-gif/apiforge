package com.lingye.server.sqlasset;

import com.lingye.server.RuleException;
import com.lingye.server.sql.ParameterPolicy;
import com.lingye.server.sql.ScriptPolicy;
import com.lingye.server.workflow.WorkflowEngine;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.UUID;

/** Pure catalog edits. The calling Platform owns persistence and reference checks. */
public final class SqlAssetLibrary {
    private static final ObjectMapper JSON=new ObjectMapper();
    private SqlAssetLibrary() {}
    public static ObjectNode create(ArrayNode assets,String appId,JsonNode body) {
        String code=body.path("code").asString().trim();
        if(!code.matches("[A-Za-z_][A-Za-z0-9_-]{0,62}"))throw RuleException.bad("SQL 标识必须以字母或下划线开头，最长 63 字符","code");
        for(JsonNode a:assets)if(a.path("appId").asString().equals(appId)&&a.path("code").asString().equals(code))throw RuleException.conflict("应用内 SQL 标识已存在");
        ObjectNode revision=revision(body,1),asset=JSON.createObjectNode();String now=Instant.now().toString();
        asset.put("id",UUID.randomUUID().toString());asset.put("appId",appId);asset.put("code",code);asset.put("name",name(body));asset.put("rowVersion",1);asset.put("latestRevision",1);asset.put("createdAt",now);asset.put("updatedAt",now);asset.putArray("revisions").add(revision);assets.add(asset);
        return asset.deepCopy();
    }
    public static ObjectNode update(ArrayNode assets,String appId,String id,JsonNode body) {
        ObjectNode current=get(assets,appId,id);
        if(!body.path("rowVersion").isIntegralNumber())throw RuleException.bad("更新 SQL 必须携带 rowVersion","rowVersion");
        if(body.path("rowVersion").asLong()!=current.path("rowVersion").asLong())throw RuleException.versionConflict("SQL 已被其他人修改，请刷新",current.path("rowVersion").asLong());
        if(body.has("code")&&!body.path("code").asString().equals(current.path("code").asString()))throw RuleException.bad("SQL 标识创建后不可修改","code");
        int number=current.path("latestRevision").asInt()+1;ObjectNode rev=revision(body,number);String name=name(body);
        ((ArrayNode)current.get("revisions")).add(rev);current.put("latestRevision",number);current.put("rowVersion",current.path("rowVersion").asLong()+1);current.put("name",name);current.put("updatedAt",Instant.now().toString());return current.deepCopy();
    }
    public static ObjectNode get(ArrayNode assets,String appId,String id) {
        for(JsonNode a:assets)if(a.path("id").asString().equals(id)&&a.path("appId").asString().equals(appId))return (ObjectNode)a;
        throw RuleException.notFound("SQL 资产不存在");
    }
    public static JsonNode resolve(ArrayNode assets,String appId,String code,int revision) {
        for(JsonNode a:assets)if(a.path("appId").asString().equals(appId)&&a.path("code").asString().equals(code)) {
            for(JsonNode r:a.path("revisions"))if(r.path("revision").asInt()==revision)return r.deepCopy();
        }
        throw RuleException.notFound("SQL 修订不存在："+code+" v"+revision);
    }
    public static void remove(ArrayNode assets,String appId,String id) {
        get(assets,appId,id);for(int i=0;i<assets.size();i++)if(assets.get(i).path("id").asString().equals(id)){assets.remove(i);return;}
    }
    private static ObjectNode revision(JsonNode body,int number) {
        String ds=body.path("datasourceId").asString();if(ds.isBlank())throw RuleException.bad("请选择数据源","datasourceId");
        String sql=body.path("sql").asString();if(sql.length()>256*1024)throw RuleException.bad("SQL 超过 256 KiB");
        var prepared=ScriptPolicy.prepare(sql,"POST",null);var params=WorkflowEngine.parameters(body.path("params"));ParameterPolicy.validate(sql,"POST",params);
        for(var s:prepared.statements())if(s.affectedCountMode()==ScriptPolicy.AffectedCountMode.UNRELIABLE)throw RuleException.bad("无法可靠统计写入影响行数");
        ObjectNode r=JSON.createObjectNode();r.put("revision",number);r.put("datasourceId",ds);r.put("sql",sql);r.set("params",JSON.valueToTree(params));r.put("createdAt",Instant.now().toString());return r;
    }
    private static String name(JsonNode body) {String n=body.path("name").asString().trim();if(n.isEmpty()||n.length()>80)throw RuleException.bad("SQL 名称长度须为 1 到 80","name");return n;}
}
