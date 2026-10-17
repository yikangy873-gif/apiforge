package com.sharedagent;

import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import com.sun.net.httpserver.HttpServer;
import com.sharedagent.core.DocumentStore;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.node.ObjectNode;

class ServiceIntegrationTest {
    static Path cluster; static int pgPort; static String bin; static ConfigurableApplicationContext app;
    static final JsonMapper JSON=new JsonMapper();
    static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    static String base,cookie,csrf;
    static HttpServer mock;static int modelPort;static ExecutorService mockThreads;
    static final AtomicInteger generations=new AtomicInteger();
    static volatile String mode="valid";
    static volatile JsonNode capturedPrompt;
    static volatile String capturedSystem;
    static volatile JsonNode capturedSchema;
    static volatile CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(0);
    static final String CONTEXT="""
        {"dialect":"postgresql","tables":[{"schema":"public","name":"orders","columns":[{"name":"id","type":"bigint","nullable":false,"primaryKey":true,"unique":true}],"foreignKeys":[]}],"relations":[],"requirements":{"businessLogic":"查询订单编号","inputs":[],"outputs":[]}}
        """;
    static final String PROPOSAL="""
        {"status":"proposed","questions":[],"requirements":{"businessLogic":"查询订单编号","relations":[],"inputs":[],"outputs":[]},"assumptions":[],"proposal":{"sql":"SELECT id FROM public.orders LIMIT 10","parameters":[],"requestExample":{"json":"{}"},"responseContract":{"shape":"array","fields":[{"name":"id","valueType":"integer"}],"envelope":null},"outputFields":["id"],"usedTables":[{"schema":"public","name":"orders"}],"changeSummary":["生成查询草稿"]}}
        """;
    static void command(String...args) throws Exception {
        Process p=new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if(!p.waitFor(30,java.util.concurrent.TimeUnit.SECONDS)){p.destroyForcibly();throw new IllegalStateException("test PostgreSQL timeout");}
        if(p.exitValue()!=0) throw new IllegalStateException("test PostgreSQL command failed: "+args[0]);
    }
    @BeforeAll static void start() throws Exception {
        mock=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);modelPort=mock.getAddress().getPort();
        mockThreads=Executors.newCachedThreadPool();mock.setExecutor(mockThreads);
        mock.createContext("/v1/chat/completions",exchange->{
            try{
                var request=JSON.readTree(exchange.getRequestBody().readAllBytes());String output="{\"ok\":true}";
                if(request.path("messages").get(0).path("content").asString().contains("SQL Agent")){
                    capturedSystem=request.path("messages").get(0).path("content").asString();
                    capturedSchema=request.path("response_format").path("json_schema").path("schema");
                    capturedPrompt=JSON.readTree(request.path("messages").get(1).path("content").asString());
                    generations.incrementAndGet();String currentMode=mode;entered.countDown();release.await(8,TimeUnit.SECONDS);
                    output=PROPOSAL;
                    if(currentMode.startsWith("join_plan_")) {
                        var plan=joinPlan();
                        if(currentMode.equals("join_plan_alias"))plan.putArray("fields").addObject().put("source","ids_busi.bfm_staff.staff_name").put("outputField","employeeName");
                        if(currentMode.equals("join_plan_invalid") || currentMode.equals("join_plan_repair") && !capturedPrompt.has("validationErrors"))
                            ((ObjectNode)plan.path("joins").get(0)).put("right","ids_busi.bfm_staff_org.org_id");
                        if(currentMode.equals("join_plan_clarify")) {
                            plan.put("status","needs_clarification");plan.putArray("joins");plan.putArray("fields");plan.putArray("filters");
                            plan.withArray("questions").addObject().put("id","join_confirm").put("text","是否通过员工机构关系表关联员工和机构？");
                        }
                        output=plan.toString();
                    }
                    if(currentMode.equals("plan_valid") || currentMode.equals("plan_repair") || currentMode.equals("plan_invalid") || currentMode.equals("plan_clarify")) {
                        var plan=JSON.createObjectNode().put("status","planned").put("table","public.orders");
                        plan.putArray("questions");plan.putArray("fields").addObject().put("column","id").put("outputField","id");
                        var filters=plan.putArray("filters");
                        if(currentMode.equals("plan_valid") || currentMode.equals("plan_repair") && capturedPrompt.has("validationErrors"))filters.addObject().put("column","id").put("requestPath","id");
                        if(currentMode.equals("plan_clarify")){plan.put("status","needs_clarification");plan.putArray("fields");plan.withArray("questions").addObject().put("id","id_match").put("text","是否按 id 精确匹配？");}
                        output=plan.toString();
                    }
                    if(currentMode.equals("discussion")) output="{\"status\":\"discussed\",\"message\":\"先按编号查询，返回列表。\"}";
                    if(currentMode.equals("groovy_syntax_once") || currentMode.equals("groovy_syntax_always")){
                        var n=(ObjectNode)JSON.readTree(PROPOSAL);
                        boolean valid=currentMode.equals("groovy_syntax_once") && capturedPrompt.has("validationErrors");
                        var descriptor=JSON.createObjectNode().put("version","groovy-response.v1").put("script",valid?"return [code:200,data:rows]":"return [code:200,data:rows");
                        n.withObject("proposal").withObject("responseContract").set("envelope",descriptor);
                        output=n.toString();
                    }
                    if(currentMode.equals("malformed_always") || (currentMode.equals("malformed_once") && !capturedPrompt.has("formatRepairInstruction")))output="{\"broken\":true,}";
                    if(currentMode.equals("malformed_then_unsafe"))output=(capturedPrompt.has("formatRepairInstruction") || capturedPrompt.has("validationErrors")) ? PROPOSAL.replace("SELECT id FROM public.orders LIMIT 10","DELETE FROM public.orders") : "not-json";
                    if(currentMode.equals("invalid"))output=PROPOSAL.replace("SELECT id FROM public.orders LIMIT 10","DELETE FROM public.orders");
                    if(currentMode.equals("clarify")){var n=(ObjectNode)JSON.readTree(PROPOSAL);n.put("status","needs_clarification").putNull("proposal");n.withArray("questions").addObject().put("id","limit").put("text","返回多少条？");output=n.toString();}
                    if(currentMode.equals("clarify_large")||currentMode.equals("clarify_larger")){
                        var n=(ObjectNode)JSON.readTree(PROPOSAL);n.put("status","needs_clarification").putNull("proposal");
                        for(int i=0;i<20;i++)n.withArray("questions").addObject().put("id","question_"+i).put("text","q".repeat(currentMode.equals("clarify_large")?1500:2000));
                        output=n.toString();
                    }
                    if(currentMode.equals("clarify_shape")){var n=(ObjectNode)JSON.readTree(PROPOSAL);n.put("status","needs_clarification").putNull("proposal");n.withArray("questions").addObject().put("id","response_shape_array").put("text",com.sharedagent.sql.SqlExampleContract.SHAPE_QUESTION_TEXT);output=n.toString();}
                    if(currentMode.startsWith("example_")){
                        var n=(ObjectNode)JSON.readTree(PROPOSAL);var proposal=n.withObject("proposal");
                        proposal.put("sql","SELECT id FROM public.orders WHERE id=:id LIMIT 10");
                        String path=currentMode.equals("example_wrong_path")?"other":"data.id";
                        proposal.withArray("parameters").addObject().put("name","id").put("valueType","integer").put("required",true).put("nullable",false).put("requestPath",path).putNull("itemType").putNull("defaultValue");
                        proposal.withObject("requestExample").put("json",currentMode.equals("example_wrong_path")?"{\"other\":1}":"{\"data\":{\"id\":1}}");
                        output=n.toString();
                    }
                    if(currentMode.equals("wrong_example_field"))output=PROPOSAL.replace("SELECT id FROM", "SELECT id AS other FROM").replace("\"id\"", "\"other\"");
                }
                var envelope=JSON.createObjectNode();var choice=envelope.putArray("choices").addObject();choice.put("finish_reason","stop");choice.putObject("message").put("role","assistant").put("content",output);
                byte[] bytes=envelope.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);
            }catch(InterruptedException ignored){Thread.currentThread().interrupt();}finally{exchange.close();}
        });mock.start();
        bin=System.getenv().getOrDefault("LINGYE_PG_BIN","/opt/homebrew/opt/postgresql@16/bin");
        cluster=Files.createTempDirectory("shared-agent-test-pg-");
        try(var sock=new java.net.ServerSocket(0)){pgPort=sock.getLocalPort();}
        command(bin+"/initdb","-D",cluster.toString(),"-A","trust","-U","agent_test","--locale=C","-E","UTF8");
        command(bin+"/pg_ctl","-D",cluster.toString(),"-l",cluster.resolve("server.log").toString(),"-o","-p "+pgPort+" -h 127.0.0.1 -k /tmp","-w","start");
        boot();
    }
    static void boot() {
        SpringApplication application=new SpringApplication(AgentApplication.class);
        app=application.run("--server.port=0","--spring.datasource.url=jdbc:postgresql://127.0.0.1:"+pgPort+"/postgres",
            "--spring.datasource.username=agent_test","--spring.datasource.password=",
            "--agent.master-key="+Base64.getEncoder().encodeToString(new byte[32]),
            "--agent.admin-username=admin","--agent.admin-password=integration-test-password",
            "--agent.allowed-origins=http://127.0.0.1:"+modelPort+",http://127.0.0.1:18999","--agent.cookie-secure=false");
        base="http://127.0.0.1:"+((WebServerApplicationContext)app).getWebServer().getPort();
    }
    @AfterAll static void stop() throws Exception {
        release.countDown();
        if(app!=null)app.close();
        if(cluster!=null)command(bin+"/pg_ctl","-D",cluster.toString(),"-m","immediate","-w","stop");
        if(mock!=null)mock.stop(0);if(mockThreads!=null)mockThreads.shutdownNow();
        if(cluster!=null)try(var paths=Files.walk(cluster)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
    }
    static HttpResponse<String> req(String method,String path,String body,boolean auth) throws Exception {
        var b=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(8)).header("Content-Type","application/json");
        if(auth&&cookie!=null)b.header("Cookie",cookie).header("X-CSRF-Token",csrf);
        return HTTP.send(b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    static JsonNode login() throws Exception {
        if(cookie!=null){var existing=req("GET","/admin/v1/session",null,true);if(existing.statusCode()==200)return JSON.readTree(existing.body());}
        var r=req("POST","/admin/v1/session","{\"username\":\"admin\",\"password\":\"integration-test-password\"}",false);
        assertEquals(200,r.statusCode(),r.body());
        cookie=r.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
        var n=JSON.readTree(r.body());csrf=n.path("csrfToken").asString();assertFalse(csrf.isBlank());return n;
    }
    @Test void malformedGroovyIsRepairedBeforeReadyWithoutExecution() throws Exception {
        var fixture=configured();mode="groovy_syntax_once";int before=generations.get();
        var body=taskBody();((ObjectNode)body.path("context")).put("supportsGroovyResponse",true);
        var result=await(fixture,submit(fixture,UUID.randomUUID().toString(),body),"ready");
        assertEquals(before+2,generations.get());
        assertEquals("GROOVY_SYNTAX",capturedPrompt.path("validationErrors").get(0).path("code").asString());
        assertEquals("return [code:200,data:rows]",JSON.readTree(result.path("result").path("proposal").path("responseContract").path("envelope").path("json").asString()).path("script").asString());
        assertFalse(result.path("validation").path("runtimeVerified").asBoolean());
    }
    @Test void discussionUsesSmallSchemaAndNeverBecomesAnApplicableArtifact() throws Exception {
        var fixture=configured();mode="discussion";
        var body=taskBody();((ObjectNode)body.path("context")).put("interactionMode","discuss");
        var result=await(fixture,submit(fixture,UUID.randomUUID().toString(),body),"discussed");
        assertEquals("先按编号查询，返回列表。",result.path("result").path("message").asString());
        assertFalse(result.path("result").has("proposal"));
        assertFalse(result.path("validation").path("staticChecksPassed").asBoolean());
        assertFalse(result.path("validation").path("runtimeVerified").asBoolean());
        assertEquals(Set.of("status","message"),capturedSchema.path("properties").propertyNames());
        assertFalse(result.has("context"));
        mode="valid";((ObjectNode)body.path("context")).put("interactionMode","generate");
        var generated=await(fixture,submit(fixture,UUID.randomUUID().toString(),body),"ready");
        assertTrue(generated.path("result").path("proposal").isObject());
        assertTrue(generated.path("validation").path("staticChecksPassed").asBoolean());
    }
    @Test void discussionRejectsModelAttemptToReturnAProposal() throws Exception {
        var fixture=configured();var body=taskBody();((ObjectNode)body.path("context")).put("interactionMode","discuss");
        int before=generations.get();
        var failed=await(fixture,submit(fixture,UUID.randomUUID().toString(),body),"failed");
        assertEquals(before+3,generations.get());assertEquals("VALIDATION_FAILED",failed.path("errorCode").asString());
        assertFalse(failed.has("result"));
    }
    @Test void unrepairableGroovyFailsWithinExistingThreeCallBudget() throws Exception {
        var fixture=configured();mode="groovy_syntax_always";int before=generations.get();
        var body=taskBody();((ObjectNode)body.path("context")).put("supportsGroovyResponse",true);
        var result=await(fixture,submit(fixture,UUID.randomUUID().toString(),body),"failed");
        assertEquals(before+3,generations.get());
        assertEquals("VALIDATION_FAILED",result.path("errorCode").asString());
        assertEquals("GROOVY_SYNTAX",result.path("diagnostics").get(0).path("code").asString());
        assertFalse(result.has("result"));
    }

    @Test void modelReceivesRequestExampleTypesAheadOfStaleDraftTypes() throws Exception {
        var fixture=configured();mode="clarify";
        var context=(ObjectNode)JSON.readTree(CONTEXT);
        context.putObject("examples").put("requestJson","{\"data\":{\"id\":1}}");
        context.putArray("currentParameters").addObject().put("name","id").put("requestPath","data.id").put("type","string");
        var body=taskBody();body.set("context",context);
        String first=submit(fixture,UUID.randomUUID().toString(),body);
        await(fixture,first,"needs_clarification");
        mode="example_contract";
        var continuation=body.deepCopy().put("previousTaskId",first);
        continuation.putArray("answers").addObject().put("questionId","limit").put("value","10");
        var result=await(fixture,submit(fixture,UUID.randomUUID().toString(),continuation),"ready");
        assertEquals("ready",result.path("status").asString());
        assertTrue(capturedSystem.contains("requestExampleContract"),"derived type contract must be repeated on every model call");
        assertTrue(capturedSystem.contains("\"requestPath\":\"data.id\",\"valueType\":\"integer\""));
        assertEquals("string",capturedPrompt.path("context").path("currentParameters").get(0).path("type").asString(),"the historical draft must not be rewritten");
    }

    @Test void authRequiresLoginAndCsrf() throws Exception {
        assertEquals(401,req("GET","/admin/v1/model-connections",null,false).statusCode());
        login();
        var noCsrf=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/admin/v1/model-connections")).header("Cookie",cookie).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(403,noCsrf.statusCode());
        assertEquals(200,req("GET","/admin/v1/model-connections",null,true).statusCode());
    }
    @Test void jsonBoundariesRejectAmbiguousAndOversizedRequests()throws Exception{
        login();
        for(String body:List.of("{\"name\":\"a\",\"name\":\"b\"}","{} {}","[".repeat(65)+"0"+"]".repeat(65))){assertEquals(400,req("POST","/admin/v1/model-connections",body,true).statusCode(),body);}
        assertEquals(413,req("POST","/admin/v1/model-connections","{\"name\":\""+"x".repeat(196608)+"\"}",true).statusCode());
    }
    @Test void profilesPersistWithoutReturningSecretsAndUseOptimisticLocking() throws Exception {
        login();
        String body="{\"name\":\"test model\",\"protocol\":\"chat_completions\",\"baseUrl\":\"http://127.0.0.1:18999/v1\",\"modelId\":\"test\",\"authMode\":\"bearer\",\"apiKey\":\"never-return-this-secret\",\"outputMode\":\"json_schema\",\"timeoutSec\":5,\"maxOutputTokens\":1024,\"reasoningEffort\":\"\",\"enabled\":false}";
        var r=req("POST","/admin/v1/model-connections",body,true);assertEquals(201,r.statusCode(),r.body());
        assertFalse(r.body().contains("never-return"));assertFalse(r.body().contains("apiKey"));
        var n=JSON.readTree(r.body());String id=n.path("id").asString();
        assertTrue(n.path("credentialConfigured").asBoolean());
        var edit=(tools.jackson.databind.node.ObjectNode)JSON.readTree(body);
        edit.put("apiKey","");edit.put("version",n.path("version").asInt());
        r=req("PUT","/admin/v1/model-connections/"+id,edit.toString(),true);assertEquals(200,r.statusCode(),r.body());
        assertTrue(JSON.readTree(r.body()).path("credentialConfigured").asBoolean());
        assertEquals(409,req("PUT","/admin/v1/model-connections/"+id,edit.toString(),true).statusCode());
        app.close();boot();login();
        assertTrue(req("GET","/admin/v1/model-connections",null,true).body().contains(id));
        assertFalse(req("GET","/admin/v1/model-connections",null,true).body().contains("never-return"));
    }
    @Test void rejectsEnablingUntestedModelAndUnsupportedAgent() throws Exception {
        login();
        assertEquals(400,req("POST","/admin/v1/model-connections","{\"name\":\"bad\",\"protocol\":\"chat_completions\",\"baseUrl\":\"http://127.0.0.1:18999/v1\",\"modelId\":\"test\",\"authMode\":\"none\",\"outputMode\":\"text\",\"timeoutSec\":5,\"maxOutputTokens\":1024,\"enabled\":true}",true).statusCode());
        assertEquals(404,req("GET","/admin/v1/agents/vue-generator/settings",null,true).statusCode());
    }
    record Fixture(String profile,String client,String credential){}
    static Fixture configured()throws Exception{
        mode="valid";release.countDown();release=new CountDownLatch(0);entered=new CountDownLatch(1);login();
        String body="{\"name\":\"integration\",\"protocol\":\"chat_completions\",\"baseUrl\":\"http://127.0.0.1:"+modelPort+"/v1\",\"modelId\":\"test\",\"authMode\":\"none\",\"outputMode\":\"json_schema\",\"timeoutSec\":5,\"maxOutputTokens\":1024,\"reasoningEffort\":\"\",\"enabled\":false}";
        var r=req("POST","/admin/v1/model-connections",body,true);assertEquals(201,r.statusCode(),r.body());String profile=JSON.readTree(r.body()).path("id").asString();
        for(String kind:List.of("connection","output")){r=req("POST","/admin/v1/model-connections/"+profile+"/test","{\"kind\":\""+kind+"\"}",true);assertEquals(200,r.statusCode(),r.body());assertTrue(JSON.readTree(r.body()).path("passed").asBoolean(),r.body());}
        var p=app.getBean(DocumentStore.class).need("profiles",profile);var edit=(ObjectNode)JSON.readTree(body);edit.put("version",p.path("version").asLong()).put("enabled",true);
        r=req("PUT","/admin/v1/model-connections/"+profile,edit.toString(),true);assertEquals(200,r.statusCode(),r.body());
        r=req("POST","/admin/v1/clients","{\"name\":\"test backend\",\"tenantIds\":[\"tenant-a\"],\"modelProfileIds\":[\""+profile+"\"],\"enabled\":true,\"maxConcurrent\":1}",true);assertEquals(201,r.statusCode(),r.body());
        var c=JSON.readTree(r.body());String client=c.path("client").path("id").asString(),credential=c.path("credential").asString();
        r=req("PUT","/admin/v1/agents/sql-interface/settings","{\"clientId\":\""+client+"\",\"tenantId\":\"tenant-a\",\"modelProfileId\":\""+profile+"\",\"enabled\":true,\"version\":0}",true);assertEquals(200,r.statusCode(),r.body());
        return new Fixture(profile,client,credential);
    }
    static ObjectNode taskBody(){var n=JSON.createObjectNode().put("capability","sql.generate.v1").put("tenantId","tenant-a").put("actorId","alice").put("resourceRef","endpoint-1").put("sourceRevision","v1");n.set("context",JSON.readTree(CONTEXT));return n;}
    static HttpResponse<String> service(Fixture f,String method,String path,String body,String key,String actor)throws Exception{
        var b=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(8)).header("Content-Type","application/json").header("Authorization","Bearer "+f.credential()).header("X-Agent-Tenant","tenant-a").header("X-Agent-Actor",actor).header("X-Agent-Resource","endpoint-1");
        if(key!=null)b.header("Idempotency-Key",key);return HTTP.send(b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    static String submit(Fixture f,String key,ObjectNode body)throws Exception{var r=service(f,"POST","/v1/agents/sql-interface/tasks",body.toString(),key,"alice");assertEquals(202,r.statusCode(),r.body());return JSON.readTree(r.body()).path("id").asString();}
    static JsonNode await(Fixture f,String id,String state)throws Exception{
        for(int i=0;i<100;i++){var r=service(f,"GET","/v1/agents/sql-interface/tasks/"+id,null,null,"alice");assertEquals(200,r.statusCode(),r.body());var t=JSON.readTree(r.body());if(t.path("status").asString().equals(state))return t;Thread.sleep(100);}
        fail("Task did not reach "+state+": "+service(f,"GET","/v1/agents/sql-interface/tasks/"+id,null,null,"alice").body());return null;
    }
    @Test void malformedJsonIsRegeneratedOnceWithFullContractAndContext() throws Exception {
        var f=configured();mode="malformed_once";int before=generations.get();
        String id=submit(f,UUID.randomUUID().toString(),taskBody());await(f,id,"ready");
        assertEquals(before+2,generations.get());
        assertTrue(capturedPrompt.has("formatRepairInstruction"));
        assertTrue(capturedPrompt.path("formatError").asString().contains("JSON_SYNTAX"));
        assertEquals("{\"broken\":true,}",capturedPrompt.path("previousInvalidText").asString());
        assertEquals(JSON.readTree(CONTEXT),capturedPrompt.path("context"));
        assertTrue(capturedSystem.contains("JSON Schema"));
        assertTrue(capturedSystem.contains("additionalProperties"));
        assertTrue(capturedSystem.contains("Markdown"));
    }
    @Test void malformedClarificationContinuationRetainsAnswersAndHistory() throws Exception {
        var f=configured();mode="clarify";
        String first=submit(f,UUID.randomUUID().toString(),taskBody());await(f,first,"needs_clarification");
        var body=taskBody().put("previousTaskId",first);
        body.putArray("answers").addObject().put("questionId","limit").put("value","10");
        mode="malformed_once";int before=generations.get();
        String next=submit(f,UUID.randomUUID().toString(),body);await(f,next,"ready");
        assertEquals(before+2,generations.get());
        assertEquals(body.path("answers"),capturedPrompt.path("answers"));
        assertTrue(capturedPrompt.has("previousResult"));
        assertFalse(capturedPrompt.path("clarifications").isEmpty());
        assertTrue(capturedSystem.contains("additionalProperties"));
    }
    @Test void formatRepairStillRejectsUnsafeSqlWithinThreeCalls() throws Exception {
        var f=configured();mode="malformed_then_unsafe";int before=generations.get();
        String id=submit(f,UUID.randomUUID().toString(),taskBody());var t=await(f,id,"failed");
        assertEquals(before+3,generations.get());
        assertEquals("VALIDATION_FAILED",t.path("errorCode").asString());
        assertFalse(t.hasNonNull("result"));
    }
    @Test void repeatedMalformedJsonStopsAfterOneRepair() throws Exception {
        var f=configured();mode="malformed_always";int before=generations.get();
        String id=submit(f,UUID.randomUUID().toString(),taskBody());var t=await(f,id,"failed");
        assertEquals(before+2,generations.get());
        assertEquals("MODEL_OUTPUT_INVALID",t.path("errorCode").asString());
        assertFalse(t.hasNonNull("result"));
    }
    @Test void generationIsIdempotentScopedAndStaticallyValidated()throws Exception{
        var f=configured();int count=generations.get();String key=UUID.randomUUID().toString();var body=taskBody();String id=submit(f,key,body);
        assertEquals(id,submit(f,key,body));var t=await(f,id,"ready");assertEquals(count+1,generations.get());assertTrue(t.path("validation").path("staticChecksPassed").asBoolean());assertFalse(t.path("validation").path("runtimeVerified").asBoolean());assertFalse(t.has("context"));
        assertEquals(404,service(f,"GET","/v1/agents/sql-interface/tasks/"+id,null,null,"bob").statusCode());
        body.put("sourceRevision","v2");assertEquals(409,service(f,"POST","/v1/agents/sql-interface/tasks",body.toString(),key,"alice").statusCode());
        body.put("tenantId","tenant-other");assertEquals(403,service(f,"POST","/v1/agents/sql-interface/tasks",body.toString(),UUID.randomUUID().toString(),"alice").statusCode());
        var other=configured();assertEquals(404,service(other,"GET","/v1/agents/sql-interface/tasks/"+id,null,null,"alice").statusCode());
        assertEquals(404,service(f,"POST","/v1/agents/vue-generator/tasks",taskBody().toString(),UUID.randomUUID().toString(),"alice").statusCode());
    }
    @Test void decimalContextDigestSurvivesHttpAndPostgresWithoutRounding()throws Exception{
        var f=configured();var body=taskBody();
        var precise=JsonMapper.builder().enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
        var context=(ObjectNode)precise.readTree(CONTEXT);
        context.set("currentParameters",precise.readTree("[{\"defaultValue\":0.0000001},{\"defaultValue\":12345678901234567890.12345678901234567890}]"));
        body.set("context",context);
        String digest=new com.sharedagent.security.Secrets(Base64.getEncoder().encodeToString(new byte[32])).hash(com.sharedagent.core.Json.canonical(context).toString());
        body.put("contextDigest",digest);
        release=new CountDownLatch(1);entered=new CountDownLatch(1);
        try {
            String id=submit(f,UUID.randomUUID().toString(),body);assertTrue(entered.await(3,TimeUnit.SECONDS));
            var persisted=app.getBean(DocumentStore.class).need("tasks",id).path("context");
            assertEquals(com.sharedagent.core.Json.canonical(context).toString(),com.sharedagent.core.Json.canonical(persisted).toString());
            release.countDown();assertEquals(digest,await(f,id,"ready").path("contextDigest").asString());
        }finally{release.countDown();}
    }
    @Test void cancellingDiscardsLateResultAndRevocationInterrupts()throws Exception{
        var f=configured();release=new CountDownLatch(1);entered=new CountDownLatch(1);String id=submit(f,UUID.randomUUID().toString(),taskBody());assertTrue(entered.await(4,TimeUnit.SECONDS));
        assertEquals(404,service(f,"POST","/v1/agents/sql-interface/tasks/"+id+"/cancel",null,null,"bob").statusCode());
        assertEquals(204,service(f,"POST","/v1/agents/sql-interface/tasks/"+id+"/cancel",null,null,"alice").statusCode());release.countDown();Thread.sleep(600);
        assertFalse(await(f,id,"cancelled").has("result"));
        release=new CountDownLatch(1);entered=new CountDownLatch(1);id=submit(f,UUID.randomUUID().toString(),taskBody());assertTrue(entered.await(4,TimeUnit.SECONDS));
        var store=app.getBean(DocumentStore.class);store.locked(()->{var p=store.need("profiles",f.profile());p.put("enabled",false);store.put("profiles",f.profile(),p);return null;});
        await(f,id,"cancelled");release.countDown();
    }
    static ObjectNode planTaskBody() {
        var body=taskBody();var context=body.withObject("context");context.put("generationMode","query-plan.v1");
        context.putObject("examples").put("requestJson","{\"id\":1}");return body;
    }
    static ObjectNode joinTaskBody() {
        var body=planTaskBody();var c=body.withObject("context");c.put("supportsGroovyResponse",true);
        var tables=c.putArray("tables");
        String[][] definitions={{"bfm_staff","staff_id:bigint","staff_name:text","staff_code:text","phone:text"},
            {"bfm_staff_org","staff_id:bigint","org_id:bigint"},{"bfm_org","org_id:bigint","org_name:text"}};
        for(var definition:definitions) {
            var table=tables.addObject().put("schema","ids_busi").put("name",definition[0]);table.putArray("foreignKeys");
            var columns=table.putArray("columns");
            for(int i=1;i<definition.length;i++) {
                var parts=definition[i].split(":");boolean key=i==1&&!definition[0].equals("bfm_staff_org");
                columns.addObject().put("name",parts[0]).put("type",parts[1]).put("nullable",false).put("primaryKey",key).put("unique",key);
            }
        }
        c.withObject("requirements").put("businessLogic","根据 phone 精确查询员工，通过 staff_id 关联员工机构关系表，再通过 org_id 关联机构，返回所有匹配行。");
        c.putObject("examples").put("requestJson","{\"phone\":\"13800000000\"}")
            .put("responseJson","{\"code\":200,\"success\":true,\"data\":{\"info\":[{\"staffName\":\"员工\",\"staffCode\":\"E1\",\"orgName\":\"机构\",\"staffId\":1,\"orgId\":2}]},\"msg\":\"成功\"}");
        return body;
    }
    static ObjectNode joinPlan() {
        var plan=JSON.createObjectNode().put("status","planned").put("table","ids_busi.bfm_staff");plan.putArray("questions");
        var joins=plan.putArray("joins");
        joins.addObject().put("left","ids_busi.bfm_staff.staff_id").put("right","ids_busi.bfm_staff_org.staff_id");
        joins.addObject().put("left","ids_busi.bfm_staff_org.org_id").put("right","ids_busi.bfm_org.org_id");
        var fields=plan.putArray("fields");
        for(var mapping:List.of(new String[]{"bfm_staff.staff_name","staffName"},new String[]{"bfm_staff.staff_code","staffCode"},
                new String[]{"bfm_org.org_name","orgName"},new String[]{"bfm_staff.staff_id","staffId"},new String[]{"bfm_org.org_id","orgId"}))
            fields.addObject().put("source","ids_busi."+mapping[0]).put("outputField",mapping[1]);
        plan.putArray("filters").addObject().put("source","ids_busi.bfm_staff.phone").put("requestPath","phone");
        return plan;
    }
    @Test void joinPlanMissingOrganizationTableClarifiesWithoutCallingModel() throws Exception {
        var f=configured();mode="join_plan_valid";int count=generations.get();var body=joinTaskBody();
        var c=body.withObject("context");c.put("supportsSingleObjectResponse",true);
        var staff=c.path("tables").get(0).deepCopy();c.putArray("tables").add(staff);
        var examples=c.withObject("examples");
        examples.put("responseJson",JSON.readTree(examples.path("responseJson").asString()).path("data").path("info").get(0).toString());
        var result=await(f,submit(f,UUID.randomUUID().toString(),body),"needs_clarification");
        assertEquals(count,generations.get(),"missing selected metadata is handled locally before model generation");
        assertTrue(result.path("result").path("proposal").isNull());
        assertFalse(result.path("result").path("questions").isEmpty());
        assertTrue(result.path("errorCode").isNull());
    }
    @Test void joinPlanFlatObjectUsesRuntimeSingleRowGuard() throws Exception {
        var f=configured();mode="join_plan_valid";int count=generations.get();var body=joinTaskBody();
        var c=body.withObject("context");c.put("supportsSingleObjectResponse",true);
        var examples=c.withObject("examples");
        examples.put("responseJson",JSON.readTree(examples.path("responseJson").asString()).path("data").path("info").get(0).toString());
        var result=await(f,submit(f,UUID.randomUUID().toString(),body),"ready");
        assertEquals(count+1,generations.get());
        var proposal=result.path("result").path("proposal");
        var script=JSON.readTree(proposal.path("responseContract").path("envelope").path("json").asString()).path("script").asString();
        assertTrue(script.contains("rows.singleOrNull()"));
        assertFalse(proposal.path("sql").asString().toUpperCase(Locale.ROOT).contains("LIMIT"));
        assertTrue(new com.sharedagent.sql.SqlProposalValidator().validate(c,result.path("result")).isEmpty());
    }

    @Test void joinPlanFlatAliasClarificationCanContinueToAValidatedProposal() throws Exception {
        var f=configured();mode="join_plan_alias";int count=generations.get();var body=joinTaskBody();
        var c=body.withObject("context");c.put("supportsSingleObjectResponse",true);
        c.withObject("examples").put("responseJson","{\"employeeName\":\"示例\"}");
        String first=submit(f,UUID.randomUUID().toString(),body);
        var question=await(f,first,"needs_clarification");assertEquals(count,generations.get());
        var next=body.deepCopy().put("previousTaskId",first);
        next.putArray("answers").addObject().put("questionId",question.path("result").path("questions").get(0).path("id").asString())
            .put("value","employeeName 对应 bfm_staff.staff_name，保持单对象返回");
        var ready=await(f,submit(f,UUID.randomUUID().toString(),next),"ready");
        assertEquals(count+1,generations.get());assertFalse(capturedPrompt.path("clarifications").isEmpty());
        assertTrue(ready.path("result").path("proposal").path("sql").asString().contains("AS \"employeeName\""));
    }
    @Test void joinPlanThreeTablesUsesSourceSchemaAndPassesExistingValidator() throws Exception {
        var f=configured();mode="join_plan_valid";int count=generations.get();var body=joinTaskBody();
        var ready=await(f,submit(f,UUID.randomUUID().toString(),body),"ready");
        assertEquals(count+1,generations.get());
        var properties=capturedSchema.path("properties");assertTrue(properties.has("joins"));
        assertTrue(properties.path("fields").path("items").path("properties").has("source"));
        assertFalse(properties.path("fields").path("items").path("properties").has("column"));
        assertFalse(properties.has("sql"));assertFalse(properties.has("script"));assertFalse(properties.has("proposal"));
        var proposal=ready.path("result").path("proposal");
        assertEquals(3,proposal.path("usedTables").size());
        assertEquals(JSON.readTree("[\"staffName\",\"staffCode\",\"orgName\",\"staffId\",\"orgId\"]"),proposal.path("outputFields"));
        assertEquals("phone",proposal.path("parameters").get(0).path("requestPath").asString());
        assertTrue(proposal.path("sql").asString().contains(":phone"));
        assertTrue(new com.sharedagent.sql.SqlProposalValidator().validate(body.path("context"),ready.path("result")).isEmpty());
        assertTrue(ready.path("validation").path("staticChecksPassed").asBoolean());
        assertFalse(ready.path("validation").path("runtimeVerified").asBoolean());
        assertTrue(JSON.readTree(proposal.path("responseContract").path("envelope").path("json").asString()).path("script").asString().contains("'info'"));
    }
    @Test void joinPlanWrongAssociationRepairsWithinExistingBudget() throws Exception {
        var f=configured();mode="join_plan_repair";int count=generations.get();
        var ready=await(f,submit(f,UUID.randomUUID().toString(),joinTaskBody()),"ready");
        assertEquals(count+2,generations.get());assertTrue(capturedPrompt.has("validationErrors"));
        assertEquals("ids_busi.bfm_staff_org.org_id",capturedPrompt.path("previousInvalidOutput").path("joins").get(0).path("right").asString());
        assertEquals(3,ready.path("result").path("proposal").path("usedTables").size());
    }
    @Test void joinPlanWrongAssociationStopsAfterThreeCalls() throws Exception {
        var f=configured();mode="join_plan_invalid";int count=generations.get();
        var failed=await(f,submit(f,UUID.randomUUID().toString(),joinTaskBody()),"failed");
        assertEquals(count+3,generations.get());assertEquals("QUERY_PLAN_INVALID",failed.path("errorCode").asString());
        assertFalse(failed.has("result"));
    }
    @Test void joinPlanClarificationContinuationKeepsSourcesAndAnswers() throws Exception {
        var f=configured();mode="join_plan_clarify";var body=joinTaskBody();
        String first=submit(f,UUID.randomUUID().toString(),body);var clarification=await(f,first,"needs_clarification");
        assertTrue(clarification.path("result").path("proposal").isNull());
        var continuation=body.deepCopy().put("previousTaskId",first);
        continuation.putArray("answers").addObject().put("questionId","join_confirm").put("value","是，通过 staff_id 和 org_id 关联");
        mode="join_plan_valid";var ready=await(f,submit(f,UUID.randomUUID().toString(),continuation),"ready");
        assertEquals(continuation.path("answers"),capturedPrompt.path("answers"));
        assertFalse(capturedPrompt.path("clarifications").isEmpty());
        assertTrue(capturedSchema.path("properties").has("joins"));
        assertEquals(3,ready.path("result").path("proposal").path("usedTables").size());
    }
    @Test void queryPlanCompilesAndSemanticRepairUsesExistingBudget() throws Exception {
        var f=configured();mode="plan_repair";int count=generations.get();String id=submit(f,UUID.randomUUID().toString(),planTaskBody());
        var ready=await(f,id,"ready");assertEquals(count+2,generations.get());
        assertEquals("SELECT \"id\" AS \"id\" FROM \"public\".\"orders\" WHERE \"id\" = :id",ready.path("result").path("proposal").path("sql").asString());
        assertFalse(ready.path("validation").path("runtimeVerified").asBoolean());assertTrue(capturedSchema.path("properties").has("filters"));assertFalse(capturedSchema.path("properties").has("proposal"));
    }
    @Test void queryPlanClarificationContinuationKeepsPlanSchemaAndCompiles() throws Exception {
        var f=configured();mode="plan_clarify";String id=submit(f,UUID.randomUUID().toString(),planTaskBody());await(f,id,"needs_clarification");
        var continuation=planTaskBody().put("previousTaskId",id);continuation.putArray("answers").addObject().put("questionId","id_match").put("value","按 id 精确匹配");
        mode="plan_valid";String next=submit(f,UUID.randomUUID().toString(),continuation);var ready=await(f,next,"ready");
        assertTrue(ready.path("result").path("proposal").path("sql").asString().contains(":id"));
        assertTrue(capturedSchema.path("properties").has("filters"));assertTrue(capturedPrompt.has("answers"));
    }
    @Test void unrepairableQueryPlanNeverBecomesReadyOrExceedsThreeCalls() throws Exception {
        var f=configured();mode="plan_invalid";int count=generations.get();String id=submit(f,UUID.randomUUID().toString(),planTaskBody());
        var failed=await(f,id,"failed");assertEquals(count+3,generations.get());assertEquals("QUERY_PLAN_INVALID",failed.path("errorCode").asString());assertFalse(failed.has("result"));
    }

    @Test void invalidSqlGetsAtMostTwoRepairsAndClarificationCanResume()throws Exception{
        var f=configured();mode="invalid";int count=generations.get();String id=submit(f,UUID.randomUUID().toString(),taskBody());var failed=await(f,id,"failed");assertEquals("VALIDATION_FAILED",failed.path("errorCode").asString());assertEquals(count+3,generations.get());assertFalse(failed.has("result"));
        mode="clarify";id=submit(f,UUID.randomUUID().toString(),taskBody());await(f,id,"needs_clarification");
        mode="valid";var continuation=taskBody().put("previousTaskId",id);continuation.putArray("answers").addObject().put("questionId","limit").put("value","10");
        String next=submit(f,UUID.randomUUID().toString(),continuation);await(f,next,"ready");
        continuation.put("sourceRevision","v2");assertEquals(400,service(f,"POST","/v1/agents/sql-interface/tasks",continuation.toString(),UUID.randomUUID().toString(),"alice").statusCode());
    }
    @Test void invalidConversationContextIsRejectedBeforeModelScheduling()throws Exception{
        var f=configured();int before=generations.get();
        for(String malformed:List.of("[]","{} {}","{\"id\":1,\"id\":2}")){
            var body=taskBody();body.withObject("context").putObject("examples").put("responseJson",malformed);
            var response=service(f,"POST","/v1/agents/sql-interface/tasks",body.toString(),UUID.randomUUID().toString(),"alice");
            assertEquals(400,response.statusCode(),response.body());
        }
        var body=taskBody();body.withObject("context").putObject("previousProposal").putObject("previousProposal");
        assertEquals(400,service(f,"POST","/v1/agents/sql-interface/tasks",body.toString(),UUID.randomUUID().toString(),"alice").statusCode());
        assertEquals(before,generations.get());
    }
    @Test void examplesAndPriorProposalReachModelAndInvalidPathsOrFieldsAreBlocked()throws Exception{
        var f=configured();var body=taskBody();
        body.withObject("context").putObject("examples").put("requestJson","{\"data\":{\"id\":9007199254740993}}").put("responseJson","[{\"id\":1}]");
        var prior=(ObjectNode)JSON.readTree(PROPOSAL);prior.remove(List.of("status","questions"));body.withObject("context").set("previousProposal",prior);
        mode="example_valid";String id=submit(f,UUID.randomUUID().toString(),body);await(f,id,"ready");
        assertEquals(body.path("context").path("examples"),capturedPrompt.path("context").path("examples"));
        assertEquals(prior,capturedPrompt.path("context").path("previousProposal"));
        mode="example_wrong_path";id=submit(f,UUID.randomUUID().toString(),body);assertEquals("EXAMPLE_PARAMETER_PATH",await(f,id,"failed").path("diagnostics").get(0).path("code").asString());
        mode="wrong_example_field";id=submit(f,UUID.randomUUID().toString(),body);assertEquals("EXAMPLE_RESPONSE_FIELDS",await(f,id,"failed").path("diagnostics").get(0).path("code").asString());
        var invalidContinuation=body.deepCopy().put("previousTaskId",id);invalidContinuation.putArray("answers").addObject().put("questionId","anything").put("value","返回列表");
        assertEquals(400,service(f,"POST","/v1/agents/sql-interface/tasks",invalidContinuation.toString(),UUID.randomUUID().toString(),"alice").statusCode());
    }
    @Test void shapeConfirmationUsesBoundQuestionsSurvivesMoreClarificationAndKeepsDigest()throws Exception{
        var f=configured();var body=taskBody();body.withObject("context").putObject("examples").put("responseJson","{\"id\":1}");
        mode="valid";String bad=submit(f,UUID.randomUUID().toString(),body);assertEquals("EXAMPLE_RESPONSE_SHAPE",await(f,bad,"failed").path("diagnostics").get(0).path("code").asString());
        mode="clarify_shape";String first=submit(f,UUID.randomUUID().toString(),body);var firstTask=await(f,first,"needs_clarification");
        var continuation=body.deepCopy().put("previousTaskId",first);continuation.putArray("answers").addObject().put("questionId","response_shape_array").put("value","返回列表");
        mode="clarify";String second=submit(f,UUID.randomUUID().toString(),continuation);var secondTask=await(f,second,"needs_clarification");
        continuation=body.deepCopy().put("previousTaskId",second);continuation.putArray("answers").addObject().put("questionId","limit").put("value","10");
        mode="valid";String third=submit(f,UUID.randomUUID().toString(),continuation);var ready=await(f,third,"ready");
        assertEquals(firstTask.path("contextDigest"),secondTask.path("contextDigest"));assertEquals(firstTask.path("contextDigest"),ready.path("contextDigest"));
        assertFalse(ready.has("clarifications"));assertFalse(secondTask.has("clarifications"));
        assertEquals(body.path("context"),capturedPrompt.path("context"));
    }
    @Test void genericAffirmationsAndAnswersToOtherQuestionsDoNotChangeShape()throws Exception{
        var f=configured();var body=taskBody();body.withObject("context").putObject("examples").put("responseJson","{\"id\":1}");
        for(String questionMode:List.of("clarify_shape","clarify")){
            mode=questionMode;String first=submit(f,UUID.randomUUID().toString(),body);await(f,first,"needs_clarification");
            var continuation=body.deepCopy().put("previousTaskId",first);continuation.putArray("answers").addObject().put("questionId",questionMode.equals("clarify_shape")?"response_shape_array":"limit").put("value",questionMode.equals("clarify_shape")?"是":"返回列表");
            mode="valid";String second=submit(f,UUID.randomUUID().toString(),continuation);assertEquals("EXAMPLE_RESPONSE_SHAPE",await(f,second,"failed").path("diagnostics").get(0).path("code").asString());
        }
    }
    @Test void clarificationHistoryReservesRoomForResultBeforeAcceptingAnotherRound()throws Exception{
        assertClarificationHistoryRejectedBeforeScheduling("clarify_large");
    }
    @Test void oversizedClarificationSnapshotIsRejectedBeforeAnyTaskOrIdempotencyWrite()throws Exception{
        assertClarificationHistoryRejectedBeforeScheduling("clarify_larger");
    }
    static void assertClarificationHistoryRejectedBeforeScheduling(String clarificationMode)throws Exception{
        var f=configured();mode=clarificationMode;
        String first=submit(f,UUID.randomUUID().toString(),taskBody());await(f,first,"needs_clarification");
        var continuation=taskBody().put("previousTaskId",first);
        for(int i=0;i<20;i++)continuation.withArray("answers").addObject().put("questionId","question_"+i).put("value","a".repeat(6900));
        assertTrue(com.sharedagent.core.Json.bytes(continuation)<144*1024,"Each continuation remains within the HTTP task request budget");
        String second=submit(f,UUID.randomUUID().toString(),continuation);await(f,second,"needs_clarification");
        var store=app.getBean(DocumentStore.class);var saved=store.need("tasks",second).deepCopy();
        long tasks=store.countClient("tasks",f.client()),keys=store.countClient("idempotency",f.client());int calls=generations.get();
        continuation.put("previousTaskId",second);String rejectedKey=UUID.randomUUID().toString();entered=new CountDownLatch(1);
        var rejected=service(f,"POST","/v1/agents/sql-interface/tasks",continuation.toString(),rejectedKey,"alice");
        assertEquals(413,rejected.statusCode(),rejected.body());
        assertEquals("CLARIFICATION_HISTORY_LIMIT",JSON.readTree(rejected.body()).path("code").asString());
        assertFalse(entered.await(700,TimeUnit.MILLISECONDS),"Rejected history must not call the model");
        assertEquals(calls,generations.get());assertEquals(saved,store.need("tasks",second));
        assertEquals(tasks,store.countClient("tasks",f.client()));assertEquals(keys,store.countClient("idempotency",f.client()));
        // A failed admission leaves both the previous clarification and this idempotency key usable.
        mode="valid";continuation.withArray("answers").forEach(a->((ObjectNode)a).put("value","short answer"));
        String recovered=submit(f,rejectedKey,continuation);await(f,recovered,"ready");
    }
    @Test void expiryKeepsIdempotencyTombstoneAndRestartDoesNotReplay()throws Exception{
        var f=configured();String key=UUID.randomUUID().toString();String id=submit(f,key,taskBody());await(f,id,"ready");int calls=generations.get();
        var store=app.getBean(DocumentStore.class);store.locked(()->{store.delete("tasks",id);return null;});
        assertEquals(410,service(f,"POST","/v1/agents/sql-interface/tasks",taskBody().toString(),key,"alice").statusCode());assertEquals(calls,generations.get());
        release=new CountDownLatch(1);entered=new CountDownLatch(1);String pending=submit(f,UUID.randomUUID().toString(),taskBody());assertTrue(entered.await(4,TimeUnit.SECONDS));
        app.close();release.countDown();boot();await(f,pending,"interrupted");assertEquals(calls+1,generations.get());
    }
    @Test void activeResourceAndCapabilityGrantsCannotBeBypassed()throws Exception{
        var f=configured();release=new CountDownLatch(1);entered=new CountDownLatch(1);String id=submit(f,UUID.randomUUID().toString(),taskBody());assertTrue(entered.await(4,TimeUnit.SECONDS));
        assertEquals(409,service(f,"POST","/v1/agents/sql-interface/tasks",taskBody().toString(),UUID.randomUUID().toString(),"alice").statusCode());
        var store=app.getBean(DocumentStore.class);store.locked(()->{var c=store.need("clients",f.client());c.putArray("agentIds");store.put("clients",f.client(),c);return null;});
        assertEquals(403,service(f,"GET","/v1/agents/sql-interface/tasks/"+id,null,null,"alice").statusCode());
        assertEquals(403,service(f,"POST","/v1/agents/sql-interface/tasks",taskBody().toString(),UUID.randomUUID().toString(),"alice").statusCode());
        release.countDown();
    }
    @Test void clientCredentialRotationRevokesOldCredential()throws Exception{
        var f=configured();var c=app.getBean(DocumentStore.class).need("clients",f.client());
        var r=req("POST","/admin/v1/clients/"+f.client()+"/rotate","{\"version\":"+c.path("version").asLong()+"}",true);assertEquals(200,r.statusCode(),r.body());
        String value=JSON.readTree(r.body()).path("credential").asString();assertFalse(value.equals(f.credential()));
        assertEquals(401,service(f,"GET","/v1/capabilities",null,null,"alice").statusCode());
        assertEquals(200,service(new Fixture(f.profile(),f.client(),value),"GET","/v1/capabilities",null,null,"alice").statusCode());
        assertFalse(req("GET","/admin/v1/clients",null,true).body().contains(value));
    }
    @Test void slowProvidersStayBoundedWhileManagementAndCancellationRemainAvailable()throws Exception{
        var a=configured();var b=configured();var c=configured();
        release=new CountDownLatch(1);entered=new CountDownLatch(2);int count=generations.get();
        try{
            String first=submit(a,UUID.randomUUID().toString(),taskBody());
            String second=submit(b,UUID.randomUUID().toString(),taskBody());
            assertTrue(entered.await(3,TimeUnit.SECONDS),"Two independent connections should be able to run concurrently");
            String waiting=submit(c,UUID.randomUUID().toString(),taskBody());
            Thread.sleep(600);
            assertEquals(count+2,generations.get(),"A third slow upstream request must remain queued");
            assertEquals("queued",JSON.readTree(service(c,"GET","/v1/agents/sql-interface/tasks/"+waiting,null,null,"alice").body()).path("status").asString());
            assertEquals(429,req("POST","/admin/v1/model-connections/"+c.profile()+"/test","{\"kind\":\"connection\"}",true).statusCode(),"Admin probes share the same upstream limit");
            assertEquals(200,req("GET","/admin/v1/tasks",null,true).statusCode(),"Slow model requests must not hold the database lock");
            assertEquals(204,service(c,"POST","/v1/agents/sql-interface/tasks/"+waiting+"/cancel",null,null,"alice").statusCode());
            release.countDown();await(a,first,"ready");await(b,second,"ready");await(c,waiting,"cancelled");
            assertEquals(count+2,generations.get(),"Cancelled queued work must never call the provider");
        }finally{release.countDown();}
    }
    @Test void oneBusyClientCannotFillTheQueueAndModelProbesCannotBypassItsLease()throws Exception{
        var f=configured();release=new CountDownLatch(1);entered=new CountDownLatch(1);int count=generations.get();
        var ids=new ArrayList<String>();
        try{
            ids.add(submit(f,UUID.randomUUID().toString(),taskBody()));assertTrue(entered.await(3,TimeUnit.SECONDS));
            for(int i=2;i<=3;i++)ids.add(submit(f,UUID.randomUUID().toString(),taskBody().put("resourceRef","endpoint-"+i)));
            var rejected=service(f,"POST","/v1/agents/sql-interface/tasks",taskBody().put("resourceRef","endpoint-4").toString(),UUID.randomUUID().toString(),"alice");
            assertEquals(429,rejected.statusCode(),rejected.body());
            assertEquals("TASK_CAPACITY",JSON.readTree(rejected.body()).path("code").asString());
            assertEquals(429,req("POST","/admin/v1/model-connections/"+f.profile()+"/test","{\"kind\":\"connection\"}",true).statusCode());
            assertEquals(count+1,generations.get(),"Per-client and per-connection limits must retain queued work");
            for(String id:ids)assertEquals(204,req("POST","/admin/v1/tasks/"+id+"/cancel",null,true).statusCode());
        }finally{release.countDown();for(String id:ids)req("POST","/admin/v1/tasks/"+id+"/cancel",null,true);}
    }
}
