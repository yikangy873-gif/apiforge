package com.sharedagent.core;

import com.sharedagent.model.*;
import com.sharedagent.security.*;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;
import static com.sharedagent.core.Json.*;

@Service
public class Catalog {
    private final DocumentStore store; private final Secrets secrets; private final ModelClient model; private final ModelPermits permits; private final DraftProofs proofs;
    public Catalog(DocumentStore store,Environment env,ModelPermits permits,DraftProofs proofs){
        this.store=store;this.permits=permits;this.proofs=proofs;this.secrets=new Secrets(env.getProperty("agent.master-key",""));
        Set<String> origins=new HashSet<>();
        for(String value:env.getProperty("agent.allowed-origins","").split(","))if(!value.isBlank())origins.add(value.trim());
        model=new ModelClient(origins);
        // Detect a missing or wrong deployment key at startup, without exposing ciphertext or plaintext.
        for(ObjectNode profile:store.all("profiles"))if(profile.hasNonNull("encryptedKey"))secrets.decrypt(profile.path("encryptedKey").asString());
    }
    public Secrets secrets(){return secrets;}
    public ModelClient model(){return model;}
    public ModelEndpoint endpoint(JsonNode p){return endpoint(p,p.hasNonNull("encryptedKey")?secrets.decrypt(p.path("encryptedKey").asString()):"");}
    private ModelEndpoint endpoint(JsonNode p,String apiKey){return new ModelEndpoint(p.path("protocol").asString(),p.path("baseUrl").asString(),p.path("modelId").asString(),p.path("authMode").asString(),apiKey,p.path("outputMode").asString(),p.path("timeoutSec").asInt(),p.path("maxOutputTokens").asInt(),p.path("reasoningEffort").asString(""));}
    private String fingerprint(JsonNode config,String apiKey){return DraftProofs.fingerprint(config,apiKey,secrets::hash);}
    public List<ObjectNode> profiles(){return store.all("profiles").stream().map(this::publicProfile).toList();}
    public ObjectNode publicProfile(ObjectNode source){var n=source.deepCopy();n.put("credentialConfigured",n.hasNonNull("encryptedKey"));n.remove("encryptedKey");return n;}
    public ObjectNode saveProfile(String id,JsonNode request){
        fields(request,"name","protocol","baseUrl","modelId","authMode","apiKey","clearApiKey","outputMode","timeoutSec","maxOutputTokens","reasoningEffort","enabled","version");
        text(request,"name",100);bool(request,"enabled");validateConfig(request);
        return store.locked(()->{
            ObjectNode old=id==null?null:store.need("profiles",id);
            if(old!=null)version(request,old);else capacity("profiles",100);
            var n=(ObjectNode)request.deepCopy();n.remove(List.of("apiKey","clearApiKey","version"));
            n.put("id",old==null?UUID.randomUUID().toString():id);n.put("reasoningEffort",request.path("reasoningEffort").asString(""));
            String newKey=request.path("apiKey").asString("");boolean clear=request.path("clearApiKey").asBoolean(false);
            require(!clear||newKey.isBlank(),"清除密钥与填写新密钥不能同时进行");
            if(!newKey.isBlank())n.put("encryptedKey",secrets.encrypt(newKey));
            else if(!clear&&old!=null&&old.hasNonNull("encryptedKey"))n.set("encryptedKey",old.get("encryptedKey"));
            // Saving an incomplete bearer profile is allowed; probes and enabling require a credential.
            ModelEndpoint endpoint=endpoint(n);
            if(endpoint.authMode().equals("bearer")&&endpoint.apiKey().isBlank())endpoint=new ModelEndpoint(endpoint.protocol(),endpoint.baseUrl(),endpoint.modelId(),"bearer","unconfigured",endpoint.outputMode(),endpoint.timeoutSec(),endpoint.maxOutputTokens(),endpoint.reasoningEffort());
            try{model.validateEndpoint(endpoint);}catch(ModelException e){throw new ApiException(400,e.code(),e.getMessage());}
            boolean changed=old==null||!config(old).equals(config(n));
            // A changed configuration counts as tested only when exactly this draft passed both probes before saving.
            String draft=changed?fingerprint(n,endpoint(n).apiKey()):null;
            boolean proven=draft!=null&&proofs.passedBoth(id,draft);
            n.put("connectionTest",proven?"passed":changed?"untested":old.path("connectionTest").asString());
            n.put("outputTest",proven?"passed":changed?"untested":old.path("outputTest").asString());
            if(proven)n.put("testedAt",Instant.now().toString());else n.set("testedAt",changed?MAPPER.nullNode():old.path("testedAt"));
            require(!n.path("enabled").asBoolean()||tested(n),"启用前请先在当前配置下通过连接测试和结构化输出测试");
            n.put("version",old==null?1:old.path("version").asLong()+1);
            store.put("profiles",n.path("id").asString(),n);audit("model.saved",n.path("id").asString());
            if(proven)proofs.forget(id,draft);
            return publicProfile(n);
        });
    }
    private ObjectNode config(ObjectNode source){var n=source.deepCopy();n.remove(List.of("id","name","enabled","version","connectionTest","outputTest","testedAt","credentialConfigured"));return n;}
    public boolean tested(JsonNode p){return "passed".equals(p.path("connectionTest").asString())&&"passed".equals(p.path("outputTest").asString());}
    private static void validateConfig(JsonNode request){
        text(request,"protocol",32);text(request,"baseUrl",2048);text(request,"modelId",512);text(request,"authMode",16);text(request,"outputMode",32);
        integer(request,"timeoutSec",5,45);integer(request,"maxOutputTokens",256,16384);
        if(request.has("apiKey"))require(request.path("apiKey").isString()&&request.path("apiKey").asString().length()<=4096,"API Key 超出允许范围");
        if(request.has("clearApiKey"))bool(request,"clearApiKey");
        if(request.has("reasoningEffort"))require(request.path("reasoningEffort").isString(),"reasoningEffort 必须是字符串");
    }
    private static String testKind(JsonNode request){String kind=text(request,"kind",16);require(Set.of("connection","output").contains(kind),"未知测试类型");return kind;}
    private record Probe(boolean passed,String message,long latencyMs){}
    /** Runs one bounded probe outside any database lock. */
    private Probe probe(String permit,ModelEndpoint endpoint,String kind)throws InterruptedException{
        var lease=permits.acquire(permit);
        if(lease==null)throw new ApiException(429,"MODEL_BUSY","该模型或全局并发已满，请稍后测试");
        long start=System.nanoTime();boolean passed=false;String message;
        try(lease){
            JsonNode schema=MAPPER.readTree("{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}},\"required\":[\"ok\"],\"additionalProperties\":false}");
            var result=model.generate(endpoint,"Return only a JSON object containing the boolean ok=true. Follow the supplied schema.","Connection configuration verification. Return {\"ok\":true}.",schema,Instant.now().plusSeconds(45));
            passed=result.size()==1&&result.path("ok").isBoolean()&&result.path("ok").asBoolean();
            message=passed?(kind.equals("connection")?"模型请求成功":"结构化输出测试通过"):"模型返回内容未通过测试合同";
        }catch(ModelException e){message=e.getMessage();}
        return new Probe(passed,message,(System.nanoTime()-start)/1_000_000);
    }
    /**
     * Tests the unsaved form configuration. Nothing is persisted; a pass is remembered as a draft proof so that
     * saving exactly this configuration records it as tested. The stored key is used unless a new one is supplied.
     */
    public ObjectNode testDraft(JsonNode request)throws InterruptedException{
        fields(request,"kind","id","protocol","baseUrl","modelId","authMode","apiKey","clearApiKey","outputMode","timeoutSec","maxOutputTokens","reasoningEffort");
        String kind=testKind(request);validateConfig(request);
        String id=request.hasNonNull("id")?text(request,"id",128):null;
        ObjectNode old=id==null?null:store.need("profiles",id);
        String newKey=request.path("apiKey").asString("");boolean clear=request.path("clearApiKey").asBoolean(false);
        require(!clear||newKey.isBlank(),"清除密钥与填写新密钥不能同时进行");
        String key=!newKey.isBlank()?newKey:!clear&&old!=null&&old.hasNonNull("encryptedKey")?secrets.decrypt(old.path("encryptedKey").asString()):"";
        ModelEndpoint endpoint=endpoint(request,key);
        if(endpoint.authMode().equals("bearer")&&key.isBlank())throw new ApiException(400,"INVALID_REQUEST","请先填写 API Key 再测试");
        try{model.validateEndpoint(endpoint);}catch(ModelException e){throw new ApiException(400,e.code(),e.getMessage());}
        Probe result=probe(id==null?"draft":id,endpoint,kind);
        if(result.passed())proofs.record(id,fingerprint(request,key),kind);
        store.locked(()->{audit("model.draft-test."+(result.passed()?"passed":"failed"),id==null?"new":id);return null;});
        return object().put("passed",result.passed()).put("message",result.message()).put("latencyMs",result.latencyMs());
    }
    public ObjectNode testProfile(String id,JsonNode request)throws InterruptedException{
        fields(request,"kind");String kind=testKind(request);
        ObjectNode snapshot=store.need("profiles",id);
        Probe result=probe(id,endpoint(snapshot),kind);
        final boolean success=result.passed();final String detail=result.message();final long latency=result.latencyMs();
        return store.locked(()->{
            var p=store.need("profiles",id);if(p.path("version").asLong()!=snapshot.path("version").asLong())throw new ApiException(409,"VERSION_CONFLICT","测试期间配置已变化，请重新测试");
            p.put(kind.equals("connection")?"connectionTest":"outputTest",success?"passed":"failed");p.put("testedAt",Instant.now().toString());
            p.put("version",p.path("version").asLong()+1);if(!success)p.put("enabled",false);
            store.put("profiles",id,p);audit("model.test."+(success?"passed":"failed"),id);
            return object().put("passed",success).put("message",detail).put("latencyMs",latency);
        });
    }
    public void deleteProfile(String id,long expected){store.locked(()->{
        var p=store.need("profiles",id);version(object().put("version",expected),p);
        if(store.all("clients").stream().anyMatch(c->strings(c,"modelProfileIds",100).contains(id))||store.all("settings").stream().anyMatch(s->id.equals(s.path("modelProfileId").asString()))||hasActive("modelProfileId",id))throw new ApiException(409,"IN_USE","模型仍被接入系统、默认配置或任务引用");
        store.delete("profiles",id);audit("model.deleted",id);return null;
    });}
    public List<ObjectNode> clients(){return store.all("clients").stream().map(this::publicClient).toList();}
    public ObjectNode publicClient(ObjectNode source){var n=source.deepCopy();n.remove("credentialHash");return n;}
    public ObjectNode saveClient(String id,JsonNode request){
        fields(request,"name","tenantIds","modelProfileIds","enabled","maxConcurrent","version");text(request,"name",100);
        Set<String> tenants=strings(request,"tenantIds",100),profiles=strings(request,"modelProfileIds",100);
        require(!tenants.isEmpty(),"至少授权一个租户");bool(request,"enabled");integer(request,"maxConcurrent",1,2);
        return store.locked(()->{
            var old=id==null?null:store.need("clients",id);if(old!=null)version(request,old);else capacity("clients",100);
            for(String profile:profiles)store.need("profiles",profile);
            var n=(ObjectNode)request.deepCopy();n.put("id",old==null?UUID.randomUUID().toString():id);n.put("version",old==null?1:old.path("version").asLong()+1);
            n.put("createdAt",old==null?Instant.now().toString():old.path("createdAt").asString());n.putArray("agentIds").add("sql-interface");
            String credential=n.path("id").asString()+"."+Secrets.token();
            n.put("credentialHash",old==null?secrets.hash(credential):old.path("credentialHash").asString());
            store.put("clients",n.path("id").asString(),n);audit("client.saved",n.path("id").asString());
            if(old!=null)return publicClient(n);
            var result=object();result.set("client",publicClient(n));return result.put("credential",credential);
        });
    }
    public ObjectNode rotateClient(String id,JsonNode request){fields(request,"version");return store.locked(()->{
        var c=store.need("clients",id);version(request,c);String value=id+"."+Secrets.token();
        c.put("credentialHash",secrets.hash(value));c.put("version",c.path("version").asLong()+1);store.put("clients",id,c);audit("client.rotated",id);
        var r=object();r.set("client",publicClient(c));return r.put("credential",value);
    });}
    public void deleteClient(String id,long expected){store.locked(()->{
        var c=store.need("clients",id);version(object().put("version",expected),c);
        if(c.path("enabled").asBoolean()||hasActive("clientId",id)||store.all("settings").stream().anyMatch(s->id.equals(s.path("clientId").asString())&&s.path("enabled").asBoolean()))throw new ApiException(409,"IN_USE","请先停用接入系统和关联 Agent 配置，并结束任务");
        for(var s:store.all("settings"))if(id.equals(s.path("clientId").asString()))store.delete("settings",s.path("id").asString());
        store.delete("clients",id);audit("client.deleted",id);return null;
    });}
    public ObjectNode authenticate(String authorization){
        if(authorization==null||!authorization.startsWith("Bearer ")||authorization.length()>256)throw new ApiException(401,"CLIENT_AUTH_REQUIRED","需要有效的服务端接入凭据");
        String credential=authorization.substring(7);int dot=credential.indexOf('.');
        if(dot<1)throw new ApiException(401,"CLIENT_AUTH_REQUIRED","接入凭据无效");
        var c=store.get("clients",credential.substring(0,dot)).orElse(null);
        if(c==null||!c.path("enabled").asBoolean()||!java.security.MessageDigest.isEqual(secrets.hash(credential).getBytes(java.nio.charset.StandardCharsets.US_ASCII),c.path("credentialHash").asString().getBytes(java.nio.charset.StandardCharsets.US_ASCII)))throw new ApiException(401,"CLIENT_AUTH_REQUIRED","接入凭据无效或已停用");
        return c;
    }
    public List<ObjectNode> settings(){return store.all("settings");}
    public static String settingId(String client,String tenant){return settingId(client,tenant,"sql-interface");}
    public static String settingId(String client,String tenant,String agent){return java.util.HexFormat.of().formatHex(digest((client+"\0"+tenant+"\0"+agent).getBytes(java.nio.charset.StandardCharsets.UTF_8)));}
    private static byte[] digest(byte[] value){try{return java.security.MessageDigest.getInstance("SHA-256").digest(value);}catch(Exception e){throw new IllegalStateException();}}
    public ObjectNode saveSetting(JsonNode request){
        fields(request,"clientId","tenantId","modelProfileId","enabled","version");String client=text(request,"clientId",128),tenant=text(request,"tenantId",128),profile=text(request,"modelProfileId",128);boolean enabled=bool(request,"enabled");
        return store.locked(()->{
            var c=store.need("clients",client);String id=settingId(client,tenant);var old=store.get("settings",id).orElse(null);
            if(old!=null)version(request,old);else {require(!request.has("version")||request.path("version").asLong()==0,"新配置版本应为 0");capacity("settings",1000);}
            var p=store.need("profiles",profile);
            // Disabling must still be possible after grants have been revoked.
            if(enabled){require(c.path("enabled").asBoolean(),"接入系统未启用");require(strings(c,"tenantIds",100).contains(tenant)&&strings(c,"modelProfileIds",100).contains(profile),"接入系统未获该租户或模型授权");require(p.path("enabled").asBoolean()&&tested(p),"模型未启用或尚未通过测试");}
            var n=(ObjectNode)request.deepCopy();n.put("id",id).put("agentId","sql-interface").put("version",old==null?1:old.path("version").asLong()+1);
            store.put("settings",id,n);audit("agent.setting.saved",id);return n;
        });
    }
    public void capacity(String bucket,int max){if(store.count(bucket)>=max)throw new ApiException(429,"CAPACITY_LIMIT","配置数量已达上限");}
    public boolean hasActive(String field,String value){return store.all("tasks").stream().anyMatch(t->value.equals(t.path(field).asString())&&Set.of("queued","preparing_context","understanding","generating","validating").contains(t.path("status").asString()));}
    public void audit(String event,String resource){
        // Bounded operational audit contains identifiers only, never task content or credentials.
        var n=object().put("id",UUID.randomUUID().toString()).put("event",event).put("resourceId",resource).put("createdAt",Instant.now().toString());
        store.put("audit",n.path("id").asString(),n);
        var records=store.all("audit");for(int i=1000;i<records.size();i++)store.delete("audit",records.get(i).path("id").asString());
    }
}
