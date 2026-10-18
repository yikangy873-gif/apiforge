package com.lingye.server.workflow;

import com.lingye.server.RuleException;
import com.lingye.server.contract.Platform;
import com.lingye.server.contract.ResponseBudget;
import com.lingye.server.engine.ParamBinder;
import com.lingye.server.sql.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.util.*;

/** Sequential single-datasource workflows. Prepare freezes dependencies; execute never resolves mutable assets. */
public final class WorkflowEngine {
    private static final ObjectMapper JSON=new ObjectMapper();
    public static final int MAX_STEPS=20,MAX_BYTES=1024*1024;
    private WorkflowEngine() {}
    @FunctionalInterface public interface AssetResolver {JsonNode resolve(String code,int revision);}
    public record Request(Map<String,Object> body,Map<String,Object> query,Map<String,Object> headers,Map<String,Object> context) {}
    public record Result(boolean ok,boolean committed,boolean rolledBack,String transactionStatus,Object body,List<Map<String,Object>> steps,String failedStep,String error,String code) {}

    public static JsonNode prepare(JsonNode workflow,JsonNode mapping,String method,String datasourceId,AssetResolver resolver) {
        if(workflow==null || !workflow.isObject() || !workflow.path("steps").isArray() || workflow.path("steps").isEmpty() || workflow.path("steps").size()>MAX_STEPS)throw RuleException.bad("流程需要 1 到 20 个步骤","workflow");
        ResponseBudget.of(256*1024,null,"流程配置超过 256 KiB").check(JSON,workflow);
        ObjectNode plan=(ObjectNode)workflow.deepCopy();plan.put("schemaVersion",1);plan.put("method",method);plan.put("datasourceId",datasourceId);
        if(workflow.has("transactionMode")&&!workflow.path("transactionMode").asString().equals("singleDatasource"))throw RuleException.bad("当前仅支持同库事务");
        Set<String> previous=new LinkedHashSet<>();int statements=0;
        for(JsonNode raw:plan.path("steps")) {
            if(!raw.isObject())throw RuleException.bad("步骤必须是对象");
            ObjectNode step=(ObjectNode)raw;String name=step.path("name").asString();String type=step.path("type").asString("sql");
            if(!name.matches("[A-Za-z_][A-Za-z0-9_]{0,62}") || previous.contains(name))throw RuleException.bad("步骤名称无效或重复："+name,"workflow");
            if(!Set.of("sql","assert").contains(type))throw RuleException.bad("当前仅支持 SQL 和断言步骤");
            step.put("type",type);
            if(step.has("condition")){WorkflowValues.validate(step.get("condition"),previous,0);WorkflowValues.validateCondition(step.get("condition"));}
            if(type.equals("assert")&&!step.has("condition"))throw RuleException.bad("断言步骤必须配置条件");
            if(type.equals("sql")) {
                if(step.has("sqlAssetCode")&&!step.path("sqlAssetCode").asString().isBlank()) {
                    if(!step.path("sqlRevision").isIntegralNumber()||step.path("sqlRevision").asInt()<1)throw RuleException.bad("引用 SQL 必须指定修订版本");
                    JsonNode asset=resolver.resolve(step.path("sqlAssetCode").asString(),step.path("sqlRevision").asInt());
                    if(asset==null)throw RuleException.notFound("SQL 修订不存在");
                    step.put("sql",asset.path("sql").asString());step.set("params",asset.path("params").isArray()?asset.get("params").deepCopy():JSON.createArrayNode());step.put("datasourceId",asset.path("datasourceId").asString());
                }
                if(step.has("datasourceId")&&!step.path("datasourceId").asString().equals(datasourceId))throw RuleException.bad("所有步骤必须使用接口选择的数据源");
                step.put("datasourceId",datasourceId);
                String sql=step.path("sql").asString();var prepared=ScriptPolicy.prepare(sql,method,null);statements+=prepared.statements().size();
                if(statements>100)throw RuleException.bad("流程最多 100 条 SQL");
                for(var stmt:prepared.statements())if(stmt.affectedCountMode()==ScriptPolicy.AffectedCountMode.UNRELIABLE)throw RuleException.bad("流程不支持无法可靠统计影响行数的写入 CTE");
                List<Platform.Param> params=parameters(step.path("params"));ParameterPolicy.validate(sql,method,params);
                Set<String> names=new HashSet<>();for(var param:params)names.add(param.name());
                if(step.has("bindings")&&!step.path("bindings").isObject())throw RuleException.bad("参数映射必须是对象");
                for(var binding:step.path("bindings").properties())if(!names.contains(binding.getKey()))throw RuleException.bad("映射引用未声明参数："+binding.getKey());
                WorkflowValues.validate(step.path("bindings"),previous,0);
                String output=step.path("output").asString("many");if(!Set.of("one","many","none").contains(output))throw RuleException.bad("步骤输出必须是 one、many 或 none");step.put("output",output);
            }
            previous.add(name);
        }
        JsonNode response=mapping==null||mapping.isNull()?JSON.createObjectNode():mapping;
        ResponseBudget.of(64*1024,null,"返回映射超过 64 KiB").check(JSON,response);
        WorkflowValues.validate(response,previous,0);plan.set("responseMapping",response.deepCopy());
        if(plan.has("allowedHeaders")) {
            if(!plan.path("allowedHeaders").isArray()||plan.path("allowedHeaders").size()>20)throw RuleException.bad("请求头白名单最多 20 项");
            for(JsonNode h:plan.path("allowedHeaders"))if(!h.asString().matches("[a-z][a-z0-9-]{0,62}")||Set.of("authorization","cookie","proxy-authorization").contains(h.asString()))throw RuleException.bad("请求头名称必须小写且不能引用认证凭证");
        }
        return plan;
    }
    public static List<Platform.Param> parameters(JsonNode defs) {
        if(defs.isMissingNode()||defs.isNull())return List.of();
        if(!defs.isArray()||defs.size()>100)throw RuleException.bad("步骤参数必须是数组，最多 100 项");
        List<Platform.Param> params=new ArrayList<>();Set<String> seen=new HashSet<>();
        for(JsonNode p:defs) {
            String name=p.path("name").asString();if(!name.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")||!seen.add(name))throw RuleException.bad("参数名无效或重复："+name);
            JsonNode requestPath=p.get("requestPath");
            if(requestPath!=null && !requestPath.isNull() && !(requestPath.isString() && requestPath.asString().isBlank()))
                throw RuleException.bad("流程步骤不支持请求取值路径："+name,name);
            String type=p.path("type").asString("string");if(!Set.of("integer","number","string","boolean","array","json","jsonb").contains(type))throw RuleException.bad("不支持的参数类型："+type);
            boolean required=p.path("required").asBoolean(false);
            var param=new Platform.Param(p.path("sourceKey").asString(name),name,type,required,p.path("nullable").asBoolean(!required),p.path("hasDefault").asBoolean(false),p.has("defaultValue")?JSON.convertValue(p.get("defaultValue"),Object.class):null,p.path("description").asString(""),null,p.path("itemType").asString(null));
            ParamBinder.validateDefinition(param);params.add(param);
        }
        return List.copyOf(params);
    }
    public static Result execute(JsonNode plan,Request request,ScriptExecutor.Limits limits,SqlSession session,boolean formal,String encoding) {
        return execute(plan,request,limits,session,formal,encoding,System.nanoTime()+limits.timeoutSeconds()*1_000_000_000L);
    }
    /** The caller captures this deadline before acquiring the business connection. */
    public static Result execute(JsonNode plan,Request request,ScriptExecutor.Limits limits,SqlSession session,boolean formal,String encoding,long deadline) {
        List<Map<String,Object>> reports=new ArrayList<>();String current=null;boolean commitAttempted=false,begun=false;long totalAffected=0;
        ObjectNode root=JSON.createObjectNode(), req=root.putObject("request");
        req.set("body",JSON.valueToTree(request.body()));req.set("query",JSON.valueToTree(request.query()));
        Map<String,Object> normalizedHeaders=new LinkedHashMap<>();request.headers().forEach((name,value)->normalizedHeaders.put(name.toLowerCase(Locale.ROOT),value));
        ObjectNode headers=req.putObject("headers");for(JsonNode h:plan.path("allowedHeaders")){Object value=normalizedHeaders.get(h.asString());if(value!=null)headers.set(h.asString(),JSON.valueToTree(value));}
        root.set("context",JSON.valueToTree(request.context()));ObjectNode outputs=root.putObject("steps");
        try {
            ResponseBudget responseBudget=ResponseBudget.configured().capped(MAX_BYTES,"maxResultBytes","组合响应超过 1 MiB");
            ResponseBudget outputBudget=ResponseBudget.of(MAX_BYTES,"maxResultBytes","流程结果超过 1 MiB");
            ResponseBudget.Counter outputBytes=outputBudget.counter();outputBytes.charge(2);
            int beginBudget=remaining(deadline);session.setDeadlineNanos(deadline);session.setResponseEncoding(encoding);begun=true;session.begin(beginBudget);
            for(JsonNode step:plan.path("steps")) {
                current=step.path("name").asString();long started=System.nanoTime();remaining(deadline);
                boolean condition=!step.has("condition")||WorkflowValues.condition(step.get("condition"),root,outputBudget);
                if(step.path("type").asString().equals("assert")) {
                    if(!condition)throw new RuleException(400,step.path("errorMessage").asString("业务条件不满足"),current,null,null,null,step.path("errorCode").asString("ASSERTION_FAILED"));
                    add(reports,outputs,current,"success",null,0,started,outputBytes);continue;
                }
                if(!condition){add(reports,outputs,current,"skipped",null,0,started,outputBytes);continue;}
                List<Platform.Param> params=parameters(step.path("params"));Map<String,Object> input=new LinkedHashMap<>();
                ResponseBudget.Counter inputBytes=outputBudget.counter();inputBytes.charge(2);int mappedInputs=0;
                for(var p:params) {
                    JsonNode binding=step.path("bindings").path(p.name());
                    if(binding.isMissingNode()) {Map<String,Object> source=plan.path("method").asString().equals("GET")?request.query():request.body();if(source.containsKey(p.name()))input.put(p.name(),source.get(p.name()));}
                    else if(binding.has("ref")&&!binding.has("default")&&WorkflowValues.lookup(binding.path("ref").asString(),root).isMissingNode()) {if(p.required() || (binding.path("ref").asString().startsWith("/steps/") && !p.hasDefault()))throw RuleException.bad("映射字段不存在，需要显式默认值："+binding.path("ref").asString(),p.name());}
                    else {inputBytes.string(p.name());inputBytes.charge(mappedInputs++==0?1:2);input.put(p.name(),WorkflowValues.map(binding,root,inputBytes));}
                }
                for(var p:params) {
                    JsonNode binding=step.path("bindings").path(p.name());
                    boolean queryInput=(binding.isMissingNode() && "GET".equals(plan.path("method").asString())) || binding.path("ref").asString().startsWith("/request/query/");
                    Object value=input.get(p.name());
                    if(queryInput && value instanceof String text) {
                        String encoded=java.net.URLEncoder.encode(p.name(),java.nio.charset.StandardCharsets.UTF_8)+"="+java.net.URLEncoder.encode(text,java.nio.charset.StandardCharsets.UTF_8);
                        input.put(p.name(),ParamBinder.payloadFromQuery(List.of(p),encoded).get(p.name()));
                    }
                }
                Map<String,Object> values=ParamBinder.bind(params,input);List<Map<String,Object>> rows=List.of();int affected=0;
                var prepared=ScriptPolicy.prepare(step.path("sql").asString(),plan.path("method").asString("POST"),null);
                for(var stmt:prepared.statements()) {
                    if(stmt.affectedCountMode()==ScriptPolicy.AffectedCountMode.UNRELIABLE)throw RuleException.bad("无法可靠统计影响行数");
                    var result=StatementExecutor.query(stmt,values,remaining(deadline),limits.maxRows(),session);remaining(deadline);
                    if(result.rows().size()>limits.maxRows())throw RuleException.limit("maxReturnRows","超过返回条数上限");
                    int count=StatementExecutor.affected(stmt,result);
                    if(stmt.write()) {if(count<0)throw RuleException.bad("无法确认影响行数");affected+=count;totalAffected+=count;if(totalAffected>limits.maxAffectedRows())throw RuleException.limit("maxAffectedRows","超过流程累计写入影响行数上限");}
                    if(result.hasResultSet()) {rows=new ArrayList<>();for(var row:result.rows()){Map<String,Object> record=new LinkedHashMap<>();for(int i=0;i<result.columns().size();i++)record.put(result.columns().get(i),row.get(i));rows.add(record);}}
                }
                String shape=step.path("output").asString("many");if(shape.equals("one")&&rows.size()>1)throw RuleException.bad("步骤 "+current+" 期望单条结果，实际返回多条");
                Object data=shape.equals("none")?null:shape.equals("one")?(rows.isEmpty()?null:rows.getFirst()):rows;
                add(reports,outputs,current,"success",data,affected,started,outputBytes);
            }
            current="response";remaining(deadline);Object body=WorkflowValues.map(plan.path("responseMapping"),root,responseBudget);
            responseBudget.check(JSON,body);remaining(deadline);
            if(formal){commitAttempted=true;session.commit();return new Result(true,true,false,"committed",body,List.copyOf(reports),null,null,null);}
            boolean rolled=session.rollback();if(!rolled) return new Result(false,false,false,"unknown",null,List.copyOf(reports),current,"结果未知","UNKNOWN");
            return new Result(true,false,true,"rolled_back",body,List.copyOf(reports),null,null,null);
        } catch(RuntimeException error) {
            boolean rolled=false;try{if(begun&&!commitAttempted)rolled=session.rollback();}catch(RuntimeException ignored){}
            boolean unknown=commitAttempted||(begun&&!rolled);String message=unknown?"结果未知":error.getMessage();
            Map<String,Object> failed=new LinkedHashMap<>();failed.put("name",current==null?"connection":current);failed.put("status","failed");failed.put("error",message);reports.add(failed);
            String code=unknown?"UNKNOWN":error instanceof SqlFault fault && fault.kind==SqlFault.Kind.TIMEOUT?"TIMEOUT":error instanceof RuleException r?(r.status==504?"TIMEOUT":r.resolvedCode()):"EXECUTION_FAILED";
            return new Result(false,false,!unknown&&rolled,unknown?"unknown":begun?"rolled_back":"not_started",null,List.copyOf(reports),current,message,code);
        } finally {try{session.close();}catch(RuntimeException ignored){}}
    }
    private static int remaining(long deadline) {long ns=deadline-System.nanoTime();if(ns<=0)throw RuleException.coded(504,"流程总执行时间超过限制");return (int)Math.max(1,(ns+999_999_999L)/1_000_000_000L);}
    private static void add(List<Map<String,Object>> reports,ObjectNode outputs,String name,String status,Object data,int affected,long started,ResponseBudget.Counter outputBytes) {
        Map<String,Object> r=new LinkedHashMap<>();r.put("name",name);r.put("status",status);r.put("data",data);r.put("affectedRows",affected);r.put("durationMs",(System.nanoTime()-started)/1_000_000);reports.add(r);
        Map<String,Object> output=r;
        if("skipped".equals(status)){output=new LinkedHashMap<>(r);output.remove("data");}
        if(!outputs.isEmpty())outputBytes.charge(1);outputBytes.string(name);outputBytes.charge(1);
        outputBytes.check(JSON,output);
        outputs.set(name,JSON.valueToTree(output));
    }
}
