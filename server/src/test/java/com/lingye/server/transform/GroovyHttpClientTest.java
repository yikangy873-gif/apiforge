package com.lingye.server.transform;

import com.lingye.server.RuleException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.json.JsonMapper;

class GroovyHttpClientTest {
    HttpServer server;
    ExecutorService fixtureThreads;
    GroovyHttpClient client;
    String origin;
    AtomicInteger hits;
    static final JsonMapper JSON = JsonMapper.builder().build();
    long deadline() { return System.nanoTime()+TimeUnit.SECONDS.toNanos(10); }
    Map<String,Object> options(String method,String path) { return Map.of("method",method,"url",origin+path); }
    @BeforeEach void setup() throws Exception {
        hits=new AtomicInteger();
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        fixtureThreads=Executors.newCachedThreadPool();server.setExecutor(fixtureThreads);
        server.createContext("/echo", e->{
            hits.incrementAndGet();
            byte[] input=e.getRequestBody().readAllBytes();
            var reply=new LinkedHashMap<String,Object>();
            reply.put("method",e.getRequestMethod());
            reply.put("body",input.length==0?null:JSON.readValue(input,Object.class));
            reply.put("header",e.getRequestHeaders().getFirst("X-Test"));
            byte[] out=JSON.writeValueAsBytes(reply);
            e.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
            e.sendResponseHeaders(200,out.length);e.getResponseBody().write(out);e.close();
        });
        server.createContext("/error", e->{ hits.incrementAndGet();byte[] out="declined".getBytes(StandardCharsets.UTF_8);e.sendResponseHeaders(422,out.length);e.getResponseBody().write(out);e.close(); });
        server.createContext("/redirect", e->{hits.incrementAndGet();e.getResponseHeaders().set("Location",origin+"/echo");e.sendResponseHeaders(302,-1);e.close();});
        server.createContext("/large",e->{byte[] out=new byte[262145];e.sendResponseHeaders(200,out.length);try {e.getResponseBody().write(out);}catch(Exception ignored){}finally{e.close();}});
        server.createContext("/slow",e->{e.sendResponseHeaders(200,0);try {for(int i=0;i<40;i++){e.getResponseBody().write('x');e.getResponseBody().flush();Thread.sleep(50);}}catch(Exception ignored){}finally{e.close();}});
        server.start();origin="http://127.0.0.1:"+server.getAddress().getPort();
        client=new GroovyHttpClient(new GroovyHttpClient.Settings(Set.of(origin)));
    }
    @AfterEach void close() throws Exception {client.close();server.stop(0);fixtureThreads.shutdownNow();assertTrue(fixtureThreads.awaitTermination(3,TimeUnit.SECONDS));}
    @Test void sendsAllFourMethodsAndPreservesJsonEscaping() {
        String value="quote\" slash\\ line\n中文";
        for(String method:List.of("GET","POST","PUT","DELETE")) {
            var request=new LinkedHashMap<>(options(method,"/echo"));
            if(!method.equals("GET")) request.put("body",Map.of("value",value));
            request.put("headers",Map.of("X-Test","explicit"));
            var response=client.invoker(deadline(),true,false).request(request);
            assertEquals(200,response.get("status"));
            Map<?,?> body=(Map<?,?>)response.get("body");
            assertEquals(method,body.get("method"));assertEquals("explicit",body.get("header"));
            if(!method.equals("GET"))assertEquals(Map.of("value",value),body.get("body"));
        }
        assertEquals(4,hits.get());
    }
    @Test void scriptProcessesRequestThenCombinesHttpAndSqlResults() {
        var context=new GroovyResponseTransform.RuntimeContext(Map.of("body",Map.of("id",7)),Map.of("target",origin+"/echo"),client.invoker(deadline(),true,false),deadline());
        String script="def payload=[id:request.body.id]; def reply=http.request([method:'POST',url:params.target,body:payload]); return [remote:reply.body.body,local:rows]";
        assertTrue(GroovyResponseTransform.requiresHttp(script));
        assertFalse(GroovyResponseTransform.requiresHttp("return [text:'http.request([:])']"));
        assertEquals(Map.of("remote",Map.of("id",7),"local",List.of(Map.of("name","SQL"))),GroovyResponseTransform.evaluate(script,List.of(Map.of("name","SQL")),context));
        assertEquals(1,hits.get());
    }
    @Test void returnsNonSuccessBodyWithoutRetrying() {
        assertEquals(Map.of("status",422,"body","declined"),withoutHeaders(client.invoker(deadline(),true,false).request(options("DELETE","/error"))));
        assertEquals(1,hits.get());
    }
    Map<String,Object> withoutHeaders(Map<String,Object> source){var copy=new LinkedHashMap<>(source);copy.remove("headers");return copy;}
    @Test void refusesUnconfirmedAndReadOnlyWritesBeforeNetwork() {
        var error=assertThrows(RuleException.class,()->client.invoker(deadline(),false,false).request(options("POST","/echo")));
        assertEquals("EXTERNAL_CALL_CONFIRMATION_REQUIRED",error.resolvedCode());
        for(String method:List.of("POST","PUT","DELETE")) assertThrows(RuleException.class,()->client.invoker(deadline(),true,true).request(options(method,"/echo")));
        assertThrows(RuleException.class,()->client.invoker(deadline(),true,false).request(Map.of("method","GET","url",origin+"/echo","body",Map.of())));
        assertEquals(0,hits.get());
    }
    @Test void refusesRedirectsAndDoesNotCallTarget() {
        assertThrows(RuleException.class,()->client.invoker(deadline(),true,false).request(options("GET","/redirect")));
        assertEquals(1,hits.get());
    }
    @Test void originAllowlistAndSettingsRejectWildcardsPathsAndCredentials() {
        for(String bad:List.of("http://*.example.com","https://example.com/path","https://user:secret@example.com","http://example.com?token=x","ftp://example.com","http://example.com/#f"))
            assertThrows(IllegalArgumentException.class,()->new GroovyHttpClient.Settings(Set.of(bad)),bad);
        try(var disabled=new GroovyHttpClient(new GroovyHttpClient.Settings(Set.of()))) {
            var error=assertThrows(RuleException.class,()->disabled.invoker(deadline(),true,false).request(options("GET","/echo?token=secret")));
            assertFalse(error.getMessage().contains("secret"));
        }
        assertThrows(RuleException.class,()->client.invoker(deadline(),true,false).request(Map.of("method","GET","url",origin.replace("127.0.0.1","localhost")+"/echo")));
        assertEquals(0,hits.get());
    }
    @Test void rejectsReservedHeadersInjectionAndOversizeBodies() {
        for(var header:List.of(Map.of("Host","evil"),Map.of("Content-Length","1"),Map.of("Connection","close"),Map.of("X-Test","a\r\nb"),Map.of("X-Test","x".repeat(17000))))
            assertThrows(RuleException.class,()->client.invoker(deadline(),true,false).request(Map.of("method","POST","url",origin+"/echo","headers",header)));
        assertThrows(RuleException.class,()->client.invoker(deadline(),true,false).request(Map.of("method","POST","url",origin+"/echo","body","x".repeat(262145))));
        assertEquals(0,hits.get());
    }
    @Test void rejectsOversizeResponseAndFifthCall() {
        assertThrows(RuleException.class,()->client.invoker(deadline(),true,false).request(options("GET","/large")));
        var invoker=client.invoker(deadline(),true,false);
        for(int i=0;i<4;i++)invoker.request(options("GET","/echo"));
        assertThrows(RuleException.class,()->invoker.request(options("GET","/echo")));
        assertEquals(4,hits.get());
    }
    @Test void totalDeadlineIncludesSlowBodyAndClosedClientCannotSend() {
        long started=System.nanoTime();
        assertThrows(RuleException.class,()->client.invoker(started+TimeUnit.MILLISECONDS.toNanos(180),true,false).request(options("GET","/slow")));
        assertTrue(System.nanoTime()-started<TimeUnit.SECONDS.toNanos(2));
        assertThrows(RuleException.class,()->client.invoker(System.nanoTime()-1,true,false).request(options("GET","/echo")));
        client.close();assertThrows(RuleException.class,()->client.invoker(deadline(),true,false).request(options("GET","/echo")));
        assertEquals(0,hits.get());
    }
    @Test void networkTimeDoesNotConsumeInterpreterCpuBudget() {
        var context=new GroovyResponseTransform.RuntimeContext(Map.of(),Map.of(), options->{try{Thread.sleep(600);}catch(InterruptedException e){throw new RuntimeException(e);}return Map.of("status",200,"body",Map.of("id",1));},deadline());
        assertEquals(Map.of("id",1),GroovyResponseTransform.evaluate("def reply=http.request([method:'GET',url:'http://example.test']);return reply.body",List.of(),context));
    }
    @Test void abruptConnectionFailureDoesNotRetryAnyMethod() throws Exception {
        try (ServerSocket listener=new ServerSocket(0,8,InetAddress.getByName("127.0.0.1"));
             var noRetryClient=new GroovyHttpClient(new GroovyHttpClient.Settings(Set.of("http://127.0.0.1:"+listener.getLocalPort())))) {
            AtomicInteger requests=new AtomicInteger();
            Future<?> handler=fixtureThreads.submit(()->{
                try { while (!Thread.currentThread().isInterrupted()) {
                    try(Socket connection=listener.accept()) {
                        var input=new BufferedReader(new InputStreamReader(connection.getInputStream(),StandardCharsets.US_ASCII));
                        if(input.readLine()!=null)requests.incrementAndGet();
                        String line;while((line=input.readLine())!=null&&!line.isEmpty()){}
                    }
                }} catch(Exception ignored) {}
            });
            for(String method:List.of("GET","POST","PUT","DELETE")) {
                var error=assertThrows(RuleException.class,()->noRetryClient.invoker(deadline(),true,false).request(Map.of("method",method,"url","http://127.0.0.1:"+listener.getLocalPort()+"/?token=hidden")));
                assertFalse(error.getMessage().contains("hidden"));
            }
            assertEquals(4,requests.get());
            listener.close();handler.get(2,TimeUnit.SECONDS);
        }
    }
    @Test void closesInFlightBodyAndWorkerThreads() throws Exception {
        CountDownLatch entered=new CountDownLatch(1);
        server.createContext("/blocked",e->{entered.countDown();e.sendResponseHeaders(200,0);try{while(true){e.getResponseBody().write('x');e.getResponseBody().flush();Thread.sleep(100);}}catch(Exception ignored){}finally{e.close();}});
        var call=fixtureThreads.submit(()->client.invoker(deadline(),true,false).request(options("GET","/blocked")));
        assertTrue(entered.await(2,TimeUnit.SECONDS));client.close();
        assertThrows(ExecutionException.class,()->call.get(2,TimeUnit.SECONDS));
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while(System.nanoTime()<until && Thread.getAllStackTraces().keySet().stream().anyMatch(t->t.isAlive()&&t.getName().startsWith("lingye-groovy-http-"))) Thread.sleep(10);
        assertFalse(Thread.getAllStackTraces().keySet().stream().anyMatch(t->t.isAlive()&&t.getName().startsWith("lingye-groovy-http-")));
    }
    @Test void rejectsSlowOversizeChunkedBodyWithoutDraining() {
        server.createContext("/chunked-large",e->{e.sendResponseHeaders(200,0);try {e.getResponseBody().write(new byte[262145]);e.getResponseBody().flush();Thread.sleep(3000);e.getResponseBody().write('x');}catch(Exception ignored){}finally{e.close();}});
        long started=System.nanoTime();
        assertThrows(RuleException.class,()->client.invoker(deadline(),true,false).request(options("GET","/chunked-large")));
        assertTrue(System.nanoTime()-started<TimeUnit.SECONDS.toNanos(2));
    }
    @Test void configuredNetworkTimeoutCapsLongRequestDeadline() {
        try (var shortClient=new GroovyHttpClient(new GroovyHttpClient.Settings(Set.of(origin),100))) {
            long started=System.nanoTime();
            var error=assertThrows(RuleException.class,()->shortClient.invoker(deadline(),true,false).request(options("GET","/slow")));
            assertEquals("EXTERNAL_HTTP_TIMEOUT",error.resolvedCode());
            assertTrue(System.nanoTime()-started<TimeUnit.SECONDS.toNanos(1));
        }
    }
    @Test void deadlineStillAppliesAfterInvokerReturnsAndContextIsBounded() {
        var expiredDuringCall=new GroovyResponseTransform.RuntimeContext(Map.of(),Map.of(),options->{try{Thread.sleep(100);}catch(InterruptedException e){throw new RuntimeException(e);}return Map.of("body",Map.of());},System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(50));
        assertThrows(RuleException.class,()->GroovyResponseTransform.evaluate("return http.request([:])",List.of(),expiredDuringCall));
        var huge=new GroovyResponseTransform.RuntimeContext(Map.of("body","x".repeat(262145)),Map.of(),null,deadline());
        assertThrows(RuleException.class,()->GroovyResponseTransform.evaluate("return [:]",List.of(),huge));
        assertThrows(RuleException.class,()->GroovyResponseTransform.evaluate("return http.request([:])",List.of()));
    }
    @Test void rejectsCapabilitiesAliasesShadowingAndReflection() {
        for(String script:List.of("def alias=http; return alias.request([:])","return http.class","return http.request.getClass()","return rows.collect { http -> http.request([:]) }","def params=[:];return params","return http.request([:]).getClass()"))
            assertThrows(RuleException.class,()->GroovyResponseTransform.validate(script),script);
    }
}
