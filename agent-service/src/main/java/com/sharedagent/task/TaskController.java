package com.sharedagent.task;

import com.sharedagent.core.*;
import com.sharedagent.capability.AgentRegistry;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.util.*;

@RestController
public class TaskController {
    private final AgentTasks tasks;private final Catalog catalog;private final AgentRegistry registry;
    public TaskController(AgentTasks tasks,Catalog catalog,AgentRegistry registry){this.tasks=tasks;this.catalog=catalog;this.registry=registry;}
    @PostMapping("/v1/agents/{agent}/tasks") @ResponseStatus(HttpStatus.ACCEPTED)
    public ObjectNode create(@PathVariable("agent")String agent,@RequestHeader(value="Authorization",required=false)String auth,@RequestHeader(value="Idempotency-Key",required=false)String key,@RequestBody JsonNode n){return tasks.create(agent,catalog.authenticate(auth),key,n);}
    @GetMapping("/v1/agents/{agent}/tasks/{id}")
    public ObjectNode get(@PathVariable("agent")String agent,@PathVariable("id")String id,@RequestHeader(value="Authorization",required=false)String auth,@RequestHeader("X-Agent-Tenant")String tenant,@RequestHeader("X-Agent-Actor")String actor,@RequestHeader("X-Agent-Resource")String resource){return tasks.get(agent,catalog.authenticate(auth),tenant,actor,resource,id);}
    @PostMapping("/v1/agents/{agent}/tasks/{id}/cancel") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancel(@PathVariable("agent")String agent,@PathVariable("id")String id,@RequestHeader(value="Authorization",required=false)String auth,@RequestHeader("X-Agent-Tenant")String tenant,@RequestHeader("X-Agent-Actor")String actor,@RequestHeader("X-Agent-Resource")String resource){tasks.cancel(agent,catalog.authenticate(auth),tenant,actor,resource,id);}
    @GetMapping("/admin/v1/tasks") public List<ObjectNode> list(){return tasks.summaries();}
    @PostMapping("/admin/v1/tasks/{id}/cancel") @ResponseStatus(HttpStatus.NO_CONTENT) public void adminCancel(@PathVariable("id")String id){tasks.adminCancel(id);}
    @GetMapping("/v1/capabilities") public ObjectNode capabilities(@RequestHeader(value="Authorization",required=false)String auth){
        var c=catalog.authenticate(auth);var r=Json.object();r.putArray("agents").addObject().put("id",registry.get("sql-interface").id()).put("contractVersion","sql.generate.v1").put("artifactType","sql-interface-proposal");
        var models=r.putArray("models");var allowed=Json.strings(c,"modelProfileIds",100);for(var p:catalog.profiles())if(allowed.contains(p.path("id").asString())&&p.path("enabled").asBoolean()){var m=Json.object();for(String key:List.of("id","name","modelId","version"))m.set(key,p.path(key));models.add(m);}
        var settings=r.putArray("settings");catalog.settings().stream().filter(s->c.path("id").asString().equals(s.path("clientId").asString())&&Json.strings(c,"tenantIds",100).contains(s.path("tenantId").asString())).forEach(settings::add);
        r.putObject("limits").put("tables",20).put("contextBytes",131072).put("outputBytes",65536).put("deadlineSec",120).put("retentionSec",1800).put("maxConcurrent",c.path("maxConcurrent").asInt());return r;
    }
}
