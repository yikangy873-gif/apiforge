package com.sharedagent.core;

import com.sharedagent.security.AdminAuth;
import jakarta.servlet.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.util.*;

@RestController
public class AdminController {
    private final AdminAuth auth;private final Catalog catalog;private final DocumentStore store;
    public AdminController(AdminAuth auth,Catalog catalog,DocumentStore store){this.auth=auth;this.catalog=catalog;this.store=store;}
    @PostMapping("/admin/v1/session") public Map<String,String> login(HttpServletRequest req,HttpServletResponse res,@RequestBody JsonNode body){return auth.login(req,res,body);}
    @GetMapping("/admin/v1/session") public Map<String,String> session(HttpServletRequest req){return auth.current(req);}
    @DeleteMapping("/admin/v1/session") @ResponseStatus(HttpStatus.NO_CONTENT) public void logout(HttpServletRequest req,HttpServletResponse res){auth.logout(req,res);}
    @GetMapping("/admin/v1/model-connections") public List<ObjectNode> profiles(){return catalog.profiles();}
    @PostMapping("/admin/v1/model-connections") @ResponseStatus(HttpStatus.CREATED) public ObjectNode createProfile(@RequestBody JsonNode n){return catalog.saveProfile(null,n);}
    @PutMapping("/admin/v1/model-connections/{id}") public ObjectNode updateProfile(@PathVariable("id")String id,@RequestBody JsonNode n){return catalog.saveProfile(id,n);}
    @DeleteMapping("/admin/v1/model-connections/{id}") @ResponseStatus(HttpStatus.NO_CONTENT) public void deleteProfile(@PathVariable("id")String id,@RequestParam("version")long version){catalog.deleteProfile(id,version);}
    @PostMapping("/admin/v1/model-connections/draft-test") public ObjectNode testDraft(@RequestBody JsonNode n)throws InterruptedException{return catalog.testDraft(n);}
    @PostMapping("/admin/v1/model-connections/{id}/test") public ObjectNode testProfile(@PathVariable("id")String id,@RequestBody JsonNode n)throws InterruptedException{return catalog.testProfile(id,n);}
    @GetMapping("/admin/v1/clients") public List<ObjectNode> clients(){return catalog.clients();}
    @PostMapping("/admin/v1/clients") @ResponseStatus(HttpStatus.CREATED) public ObjectNode createClient(@RequestBody JsonNode n){return catalog.saveClient(null,n);}
    @PutMapping("/admin/v1/clients/{id}") public ObjectNode updateClient(@PathVariable("id")String id,@RequestBody JsonNode n){return catalog.saveClient(id,n);}
    @PostMapping("/admin/v1/clients/{id}/rotate") public ObjectNode rotateClient(@PathVariable("id")String id,@RequestBody JsonNode n){return catalog.rotateClient(id,n);}
    @DeleteMapping("/admin/v1/clients/{id}") @ResponseStatus(HttpStatus.NO_CONTENT) public void deleteClient(@PathVariable("id")String id,@RequestParam("version")long version){catalog.deleteClient(id,version);}
    @GetMapping("/admin/v1/sql-specification") public Map<String,Object> sqlSpecification(){
        return Map.of("scope", "global", "readOnly", true, "contractVersion", "sql.generate.v1",
                "prompt", com.sharedagent.sql.SqlProposalValidator.systemPrompt());
    }
    @GetMapping("/admin/v1/agents") public List<?> agents(){return List.of(Map.of("id","sql-interface","name","SQL 接口 Agent","available",true,"contractVersion","sql.generate.v1"));}
    @GetMapping("/admin/v1/agents/sql-interface/settings") public List<ObjectNode> settings(){return catalog.settings();}
    @PutMapping("/admin/v1/agents/sql-interface/settings") public ObjectNode setting(@RequestBody JsonNode n){return catalog.saveSetting(n);}
    @GetMapping("/health/live") public Map<String,String> live(){return Map.of("status","UP");}
    @GetMapping("/health/ready") public ResponseEntity<?> ready(){try{return ResponseEntity.ok(Map.of("status",store.ready()?"UP":"DOWN"));}catch(RuntimeException e){return ResponseEntity.status(503).body(Map.of("status","DOWN"));}}
}
