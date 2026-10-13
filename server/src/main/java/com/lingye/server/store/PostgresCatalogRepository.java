package com.lingye.server.store;

import com.lingye.server.RuleException;
import org.flywaydb.core.Flyway;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.sql.*;
import java.util.*;
import java.nio.charset.StandardCharsets;

/** PostgreSQL catalog; transaction-scoped advisory lock serializes read/validate/write across processes. */
public final class PostgresCatalogRepository implements CatalogRepository {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String url, user, password;
    public PostgresCatalogRepository(String url, String user, String password) {
        this.url=url; this.user=user; this.password=password;
        Flyway.configure().dataSource(url,user,password).locations("classpath:db/migration").load().migrate();
    }
    public Session begin() {
        try { return new Transaction(DriverManager.getConnection(url,user,password)); }
        catch(SQLException e) { throw new IllegalStateException("元库连接失败", e); }
    }
    public static UUID key(String raw) { return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8)); }
    public static UUID sourceRevision(JsonNode source) { return key(source.path("id").asString()+"@"+source.path("configVersion").asLong(1)); }
    private static UUID uuid(JsonNode node, String field) { String raw=node.path(field).asString(""); return raw.isBlank()?null:UUID.fromString(raw); }
    private static String str(JsonNode node,String key,String fallback){return node.path(key).asString(fallback);}

    private static final class Transaction implements Session {
        private final Connection c;
        private boolean committed;
        Transaction(Connection c) throws SQLException {
            this.c=c; c.setAutoCommit(false);
            try(var s=c.createStatement()){ s.execute("SELECT pg_advisory_xact_lock(721906124111)"); }
        }
        public ObjectNode read() {
            try {
                ObjectNode root=JSON.createObjectNode(); root.put("schemaVersion",2);
                try(var s=c.createStatement(); var r=s.executeQuery("SELECT name,value::text FROM ly_catalog_extension")) {
                    while(r.next()) root.set(r.getString(1),JSON.readTree(r.getString(2)));
                }
                readEntities(root,"apps","ly_app"); readEntities(root,"sources","ly_datasource"); readEntities(root,"endpoints","ly_endpoint");
                var assets=root.putArray("sqlAssets");
                try(var s=c.createStatement();var r=s.executeQuery("SELECT runtime_json::text FROM ly_sql_asset ORDER BY id")){while(r.next())assets.add(JSON.readTree(r.getString(1)));}
                hydrateRelations(root);
                return root;
            } catch(Exception e){throw failure(e);}
        }
        private void readEntities(ObjectNode root,String field,String table) throws Exception {
            var items=root.putArray(field);
            try(var s=c.createStatement();var r=s.executeQuery("SELECT runtime_json::text FROM "+table+" ORDER BY created_at,id")) {
                while(r.next()) {String json=r.getString(1); if(json==null) throw new IllegalStateException("元库含旧迁移记录，请使用安全迁移重建到空目标库"); items.add(JSON.readTree(json));}
            }
        }
        private static final Map<String,String> CONFIG_COLUMNS = Map.ofEntries(
            Map.entry("method","method"),Map.entry("path","path"),Map.entry("contentType","content_type"),
            Map.entry("sql","sql_text"),Map.entry("params","params_json"),Map.entry("datasourceId","datasource_id"),
            Map.entry("timeoutSec","timeout_sec"),Map.entry("maxReturnRows","max_return_rows"),Map.entry("maxAffectedRows","max_affected_rows"),
            Map.entry("responseShape","response_shape"),Map.entry("responseTemplate","response_template"),
            Map.entry("successCode","success_code"),Map.entry("successMessage","success_message"),Map.entry("failureCode","failure_code"),Map.entry("failureMessage","failure_message"),
            Map.entry("mode","mode"),Map.entry("workflow","workflow_json"),Map.entry("responseEncoding","response_encoding"));
        private void overlayRevision(ObjectNode target, JsonNode row) {
            for(var field:CONFIG_COLUMNS.entrySet()) if(row.has(field.getValue()) && (target.has(field.getKey()) || !Set.of("mode","workflow").contains(field.getKey()))) target.set(field.getKey(),row.get(field.getValue()));
        }
        private JsonNode one(String sql,Object...args)throws Exception {
            try(var q=c.prepareStatement(sql)){for(int i=0;i<args.length;i++)q.setObject(i+1,args[i]);try(var r=q.executeQuery()){return r.next()?JSON.readTree(r.getString(1)):null;}}
        }
        /** Resolve live configuration through the relational draft/release/route pointers. */
        private void hydrateRelations(ObjectNode root)throws Exception {
            for(JsonNode item:root.path("sqlAssets")) {
                ObjectNode asset=(ObjectNode)item;var revisions=asset.putArray("revisions");
                try(var q=c.prepareStatement("SELECT runtime_json::text,sql_text,params_json::text,datasource_id FROM ly_sql_asset_revision WHERE asset_id=? ORDER BY revision_no")) {
                    q.setString(1,str(asset,"id",""));try(var r=q.executeQuery()){while(r.next()){ObjectNode revision=(ObjectNode)JSON.readTree(r.getString(1));revision.put("sql",r.getString(2));revision.set("params",JSON.readTree(r.getString(3)));revision.put("datasourceId",r.getString(4));revisions.add(revision);}}
                }
            }
            for(JsonNode item:root.path("apps")) {
                ObjectNode app=(ObjectNode)item;JsonNode row=one("SELECT to_jsonb(a)::text FROM ly_app a WHERE id=?",uuid(app,"id"));
                app.set("name",row.get("name"));app.set("code",row.get("code"));
            }
            for(JsonNode item:root.path("sources")) {
                ObjectNode source=(ObjectNode)item;JsonNode row=one("SELECT to_jsonb(r)::text FROM ly_datasource_active a JOIN ly_datasource_revision r ON r.id=a.revision_id WHERE a.datasource_id=?",uuid(source,"id"));
                if(row==null)throw new IllegalStateException("数据源生效修订缺失");
                for(var field:Map.of("host","host","port","port","database","database_name","schema","schema_name","username","username","options","options","configVersion","revision_no").entrySet())source.set(field.getKey(),row.get(field.getValue()));
                if(row.path("runtime_json").has("passwordCipher"))source.set("passwordCipher",row.path("runtime_json").get("passwordCipher"));
            }
            for(JsonNode item:root.path("endpoints")) {
                ObjectNode ep=(ObjectNode)item;UUID id=uuid(ep,"id");
                JsonNode draft=one("SELECT to_jsonb(r)::text FROM ly_endpoint_draft d JOIN ly_endpoint_revision r ON r.id=d.revision_id WHERE d.endpoint_id=?",id);
                if(draft==null)throw new IllegalStateException("接口草稿修订缺失");
                overlayRevision(ep,draft);
                if(draft.path("runtime_json").has("revisionId"))ep.set("revisionId",draft.path("runtime_json").get("revisionId"));
                JsonNode entity=one("SELECT to_jsonb(e)::text FROM ly_endpoint e WHERE id=?",id);
                ep.set("name",entity.get("name"));ep.set("rowVersion",entity.get("row_version"));
                for(JsonNode h:ep.path("revisionHistory")) {
                    JsonNode row=one("SELECT to_jsonb(r)::text FROM ly_endpoint_revision r WHERE endpoint_id=? AND runtime_json->>'revisionId'=? ORDER BY revision_no LIMIT 1",id,str(h,"revisionId",""));
                    if(row!=null)overlayRevision((ObjectNode)h,row);
                }
                JsonNode route=one("SELECT to_jsonb(a)::text FROM ly_active_route a WHERE endpoint_id=?",id);
                if(route==null) {
                    if(ep.path("published").asBoolean(false)){ep.put("published",false);ep.remove("publishedSnapshot");ep.putNull("publishedAt");ep.putNull("publishedStamp");ep.putNull("publishedRevisionId");}
                } else {
                    ObjectNode snapshot=((ObjectNode)route.path("snapshot_json")).deepCopy();
                    JsonNode published=one("SELECT to_jsonb(r)::text FROM ly_endpoint_revision r WHERE id=?",UUID.fromString(route.path("revision_id").asString()));
                    overlayRevision(snapshot,published);snapshot.set("method",route.get("method"));snapshot.set("path",route.get("path_normalized"));
                    ep.put("published",true);ep.set("publishedSnapshot",snapshot);ep.set("publishedStamp",snapshot.get("stamp"));ep.set("publishedRevisionId",snapshot.get("revisionId"));
                }
            }
        }

        public void save(ObjectNode root) {
            try {
                for(var entry:root.properties()) if(!Set.of("apps","sources","endpoints","sqlAssets").contains(entry.getKey()))
                    exec("INSERT INTO ly_catalog_extension(name,value) VALUES (?,?::jsonb) ON CONFLICT(name) DO UPDATE SET value=excluded.value",entry.getKey(),entry.getValue().toString());
                Set<UUID> epIds=new HashSet<>(); for(JsonNode ep:root.path("endpoints"))epIds.add(uuid(ep,"id"));
                for(UUID id:ids("ly_endpoint")) if(!epIds.contains(id)) deleteEndpoint(id);
                for(JsonNode app:root.path("apps"))
                    exec("INSERT INTO ly_app(id,name,code,runtime_json) VALUES (?,?,?,?::jsonb) ON CONFLICT(id) DO UPDATE SET name=excluded.name,code=excluded.code,runtime_json=excluded.runtime_json,updated_at=now()",uuid(app,"id"),str(app,"name",""),str(app,"code",""),app.toString());
                Map<String,JsonNode> sources=new HashMap<>();
                for(JsonNode source:root.path("sources")){sources.put(str(source,"id",""),source);saveSource(source);}
                Set<String> assetIds=new HashSet<>();
                for(JsonNode asset:root.path("sqlAssets")){String id=str(asset,"id","");assetIds.add(id);exec("INSERT INTO ly_sql_asset(id,runtime_json) VALUES (?,?::jsonb) ON CONFLICT(id) DO UPDATE SET runtime_json=excluded.runtime_json",id,asset.toString());
                    for(JsonNode revision:asset.path("revisions")) {
                        JsonNode previous=one("SELECT runtime_json::text FROM ly_sql_asset_revision WHERE asset_id=? AND revision_no=?",id,revision.path("revision").asLong());
                        if(previous!=null && !previous.equals(revision))throw RuleException.conflict("SQL 历史修订不可修改");
                        exec("INSERT INTO ly_sql_asset_revision(asset_id,revision_no,sql_text,params_json,datasource_id,runtime_json) VALUES (?,?,?,?::jsonb,?,?::jsonb) ON CONFLICT DO NOTHING",id,revision.path("revision").asLong(),str(revision,"sql",""),revision.path("params").toString(),str(revision,"datasourceId",""),revision.toString());
                    }
                }
                try(var s=c.createStatement();var r=s.executeQuery("SELECT id FROM ly_sql_asset")){List<String> removed=new ArrayList<>();while(r.next())if(!assetIds.contains(r.getString(1)))removed.add(r.getString(1));for(String id:removed)exec("DELETE FROM ly_sql_asset WHERE id=?",id);}
                for(JsonNode ep:root.path("endpoints"))saveEndpoint(ep,root,sources);
                Set<UUID> dsIds=new HashSet<>();for(JsonNode source:root.path("sources"))dsIds.add(uuid(source,"id"));
                for(UUID id:ids("ly_datasource"))if(!dsIds.contains(id)) {
                    exec("UPDATE ly_endpoint_revision SET datasource_id=NULL,datasource_rev_id=NULL WHERE datasource_id=?",id);
                    exec("DELETE FROM ly_datasource_active WHERE datasource_id=?",id);
                    exec("DELETE FROM ly_datasource WHERE id=?",id);
                }
                Set<UUID> appIds=new HashSet<>();for(JsonNode app:root.path("apps"))appIds.add(uuid(app,"id"));
                for(UUID id:ids("ly_app"))if(!appIds.contains(id))exec("DELETE FROM ly_app WHERE id=?",id);

            } catch(Exception e){throw failure(e);}
        }
        private List<UUID> ids(String table)throws SQLException {List<UUID> ids=new ArrayList<>();try(var s=c.createStatement();var r=s.executeQuery("SELECT id FROM "+table)){while(r.next())ids.add(r.getObject(1,UUID.class));}return ids;}
        private void deleteEndpoint(UUID id)throws SQLException {
            exec("DELETE FROM ly_active_route WHERE endpoint_id=?",id);exec("DELETE FROM ly_release WHERE endpoint_id=?",id);
            exec("DELETE FROM ly_endpoint_draft WHERE endpoint_id=?",id);exec("DELETE FROM ly_endpoint WHERE id=?",id);
        }
        private void saveSource(JsonNode src)throws SQLException {
            UUID id=uuid(src,"id"),rev=sourceRevision(src),cred=key(rev+":credential");
            exec("INSERT INTO ly_credential(id,kind,name,secret_ref) VALUES (?,'db_password',?,?) ON CONFLICT(id) DO NOTHING",cred,"ds-"+rev,"meta-revision:"+rev);
            exec("INSERT INTO ly_datasource(id,name,db_type,row_version,runtime_json) VALUES (?,?,?,?,?::jsonb) ON CONFLICT(id) DO UPDATE SET name=excluded.name,db_type=excluded.db_type,row_version=excluded.row_version,runtime_json=excluded.runtime_json,updated_at=now()",id,str(src,"name",""),str(src,"dbType","postgresql"),src.path("configVersion").asLong(1),src.toString());
            exec("INSERT INTO ly_datasource_revision(id,datasource_id,revision_no,host,port,database_name,schema_name,username,options,credential_id,status,runtime_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?::jsonb) ON CONFLICT(id) DO NOTHING",rev,id,src.path("configVersion").asLong(1),str(src,"host",""),src.path("port").asInt(5432),str(src,"database",""),str(src,"schema","public"),str(src,"username",""),str(src,"options",""),cred,str(src,"status","untested"),src.toString());
            exec("INSERT INTO ly_datasource_active(datasource_id,revision_id) VALUES (?,?) ON CONFLICT(datasource_id) DO UPDATE SET revision_id=excluded.revision_id,updated_at=now()",id,rev);
        }
        private void saveEndpoint(JsonNode ep,JsonNode root,Map<String,JsonNode> sources)throws SQLException {
            UUID id=uuid(ep,"id"),app=uuid(ep,"appId");
            exec("INSERT INTO ly_endpoint(id,app_id,name,row_version,runtime_json) VALUES (?,?,?,?,?::jsonb) ON CONFLICT(id) DO UPDATE SET name=excluded.name,row_version=excluded.row_version,runtime_json=excluded.runtime_json,updated_at=now()",id,app,str(ep,"name",""),ep.path("rowVersion").asLong(1),ep.toString());
            for(JsonNode history:ep.path("revisionHistory")){UUID r=saveRevision(id,history,sources);saveReferences(id,r,ep,history,root);}
            UUID draft=saveRevision(id,ep,sources);saveReferences(id,draft,ep,ep,root);
            exec("INSERT INTO ly_endpoint_draft(endpoint_id,revision_id,row_version) VALUES (?,?,?) ON CONFLICT(endpoint_id) DO UPDATE SET revision_id=excluded.revision_id,row_version=excluded.row_version,updated_at=now()",id,draft,ep.path("rowVersion").asLong(1));
            if(ep.path("testedAt").isString() && !ep.path("testedAt").asString().isBlank()) {
                UUID test=key(id+":test:"+str(ep,"testedAt",""));
                exec("INSERT INTO ly_test_run(id,revision_id,outcome,transaction_status,message,output_fields_json) VALUES (?,?,?,'unknown',?,?::jsonb) ON CONFLICT(id) DO NOTHING",test,draft,str(ep,"testStatus","untested"),str(ep,"lastTest",""),ep.path("outputFields").isArray()?ep.path("outputFields").toString():"[]");
            }
            if(!ep.path("published").asBoolean(false)){exec("DELETE FROM ly_active_route WHERE endpoint_id=?",id);return;}
            JsonNode snap=ep.path("publishedSnapshot").isObject()?ep.path("publishedSnapshot"):ep;
            UUID revision=saveRevision(id,snap,sources);saveReferences(id,revision,ep,snap,root);
            UUID release=key(id+":release:"+revision+":"+str(ep,"publishedAt",""));
            UUID test=key(release+":proof");
            exec("INSERT INTO ly_test_run(id,revision_id,outcome,transaction_status,message) VALUES (?,?,?,'unknown',?) ON CONFLICT(id) DO NOTHING",test,revision,str(ep,"testStatus","migrated_needs_retest"),"发布快照对应的历史测试证明");
            exec("INSERT INTO ly_release(id,endpoint_id,revision_id,test_run_id,action,result) VALUES (?,?,?,?,'publish','success') ON CONFLICT(id) DO NOTHING",release,id,revision,test);
            String appCode="";for(JsonNode a:root.path("apps"))if(uuid(a,"id").equals(app))appCode=str(a,"code","");
            exec("DELETE FROM ly_active_route WHERE endpoint_id=?",id);
            exec("INSERT INTO ly_active_route(id,app_id,app_code,method,path_normalized,endpoint_id,release_id,revision_id,snapshot_json) VALUES (?,?,?,?,?,?,?,?,?::jsonb)",key(id+":route"),app,appCode,str(snap,"method","POST"),str(snap,"path","/"),id,release,revision,snap.toString());
        }
        private void saveReferences(UUID endpoint,UUID revision,JsonNode ep,JsonNode snapshot,JsonNode root)throws SQLException {
            JsonNode workflow=snapshot.path("frozenWorkflow").isObject()?snapshot.path("frozenWorkflow"):snapshot.path("workflow");
            for(JsonNode step:workflow.path("steps")) {
                String code=str(step,"sqlAssetCode","");long number=step.path("sqlRevision").asLong(0);
                if(code.isBlank() || number<1)continue;
                String assetId=null;
                for(JsonNode asset:root.path("sqlAssets"))if(str(asset,"appId","").equals(str(ep,"appId",""))&&str(asset,"code","").equals(code))assetId=str(asset,"id","");
                if(assetId==null)throw RuleException.conflict("接口引用的 SQL 资产不存在");
                exec("INSERT INTO ly_endpoint_sql_ref(endpoint_id,revision_id,asset_id,asset_revision,step_name) VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING",endpoint,revision,assetId,number,str(step,"name",""));
            }
        }
        private UUID saveRevision(UUID ep,JsonNode n,Map<String,JsonNode> sources)throws SQLException {
            ObjectNode revisionConfig=((ObjectNode)n).deepCopy();revisionConfig.remove("testInput");n=revisionConfig;
            UUID revision=uuid(n,"revisionId");if(revision==null)revision=key(ep+":legacy:"+n.toString());
            UUID ds=uuid(n,"datasourceId"),dsRev=null;
            if(ds!=null){JsonNode src=n.path("frozenSource").isObject()?n.path("frozenSource"):sources.get(ds.toString());if(src!=null){saveSourceRevisionOnly(src);dsRev=sourceRevision(src);}}
            if (n.path("frozenSource").isObject() && dsRev != null) revision=key(revision+":source:"+dsRev);
            exec("""
                INSERT INTO ly_endpoint_revision(id,endpoint_id,revision_no,method,path,content_type,sql_text,params_json,response_shape,response_template,success_code,success_message,failure_code,failure_message,datasource_id,datasource_rev_id,timeout_sec,max_return_rows,max_affected_rows,config_fingerprint,runtime_json,mode,workflow_json,response_encoding)
                VALUES (?,?,(SELECT coalesce(max(revision_no),0)+1 FROM ly_endpoint_revision WHERE endpoint_id=?),?,?,?,?,?::jsonb,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?,?::jsonb,?) ON CONFLICT(id) DO NOTHING
                """,revision,ep,ep,str(n,"method","POST"),str(n,"path","/"),str(n,"contentType","application/json"),str(n,"sql",""),n.path("params").isArray()?n.path("params").toString():"[]",str(n,"responseShape","rows"),str(n,"responseTemplate",""),str(n,"successCode","0000"),str(n,"successMessage","成功"),str(n,"failureCode","9999"),str(n,"failureMessage","失败"),ds,dsRev,n.path("timeoutSec").asInt(5),n.path("maxReturnRows").asInt(1000),n.path("maxAffectedRows").asInt(1),key(n.toString()).toString(),n.toString(),str(n,"mode","script"),n.path("workflow").isObject()?n.path("workflow").toString():"{}",str(n,"responseEncoding","legacy"));
            return revision;
        }
        private void saveSourceRevisionOnly(JsonNode src)throws SQLException {
            UUID id=uuid(src,"id"),rev=sourceRevision(src),cred=key(rev+":credential");
            exec("INSERT INTO ly_credential(id,kind,name,secret_ref) VALUES (?,'db_password',?,?) ON CONFLICT(id) DO NOTHING",cred,"ds-"+rev,"meta-revision:"+rev);
            exec("INSERT INTO ly_datasource_revision(id,datasource_id,revision_no,host,port,database_name,schema_name,username,options,credential_id,status,runtime_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?::jsonb) ON CONFLICT(id) DO NOTHING",rev,id,src.path("configVersion").asLong(1),str(src,"host",""),src.path("port").asInt(5432),str(src,"database",""),str(src,"schema","public"),str(src,"username",""),str(src,"options",""),cred,str(src,"status","untested"),src.toString());
        }
        private void exec(String sql,Object...args)throws SQLException {try(var s=c.prepareStatement(sql)){for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);s.executeUpdate();}}
        public void commit(){try{c.commit();committed=true;}catch(SQLException e){throw failure(e);}}
        public void close(){try{if(!committed)c.rollback();}catch(SQLException ignored){}finally{try{c.close();}catch(SQLException ignored){}}}
        private RuntimeException failure(Exception e){if(e instanceof SQLException s && "23505".equals(s.getSQLState()))return RuleException.conflict("配置或路由冲突",Map.of());return new IllegalStateException("元库事务失败",e);}
    }
}
