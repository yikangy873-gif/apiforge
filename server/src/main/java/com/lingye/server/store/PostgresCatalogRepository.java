package com.lingye.server.store;

import com.lingye.server.RuleException;
import org.flywaydb.core.Flyway;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.sql.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/** PostgreSQL catalog; transaction-scoped advisory lock serializes read/validate/write across processes. */
public final class PostgresCatalogRepository implements CatalogRepository {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final java.util.concurrent.Semaphore METADATA_SOURCE_READS = new java.util.concurrent.Semaphore(2);
    private final HikariDataSource readers, writers;
    private int owners;
    private boolean closeRequested;
    private boolean poolsClosed;
    public PostgresCatalogRepository(String url, String user, String password) {
        Flyway.configure().dataSource(url,user,password).locations("classpath:db/migration").load().migrate();
        readers = pool(url, user, password, "read", 8);
        try { writers = pool(url, user, password, "write", 2); }
        catch (RuntimeException error) { readers.close(); throw error; }
    }
    private static HikariDataSource pool(String url, String user, String password, String role, int size) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("lingye-catalog-" + role + "-" + UUID.randomUUID());
        // pgjdbc URL options override connection properties; clamp the parsed URL first.
        var bounded = new org.postgresql.ds.PGSimpleDataSource();
        bounded.setUrl(url); bounded.setConnectTimeout(3); bounded.setLoginTimeout(3);
        bounded.setSocketTimeout(5); bounded.setCancelSignalTimeout(1);
        config.setJdbcUrl(bounded.getURL()); config.setUsername(user); config.setPassword(password);
        config.setMaximumPoolSize(size); config.setMinimumIdle(0);
        config.setConnectionTimeout(2000); config.setValidationTimeout(1000);
        config.setInitializationFailTimeout(-1);
        config.addDataSourceProperty("connectTimeout", "3");
        config.addDataSourceProperty("socketTimeout", "5");
        config.addDataSourceProperty("cancelSignalTimeout", "1");
        config.addDataSourceProperty("ApplicationName", "lingye-catalog-" + role);
        return new HikariDataSource(config);
    }
    /** Bounded existing writer pool for brief maintenance operations; callers must close borrowed connections. */
    public javax.sql.DataSource maintenanceDataSource() { requireOpen(); return writers; }
    public Session begin() { return transaction(false); }
    public Session beginRead() { return transaction(true); }
    private Session transaction(boolean readOnly) {
        requireOpen();
        Connection connection = null;
        try {
            connection = (readOnly ? readers : writers).getConnection();
            return new Transaction(connection, readOnly);
        } catch (SQLException e) {
            if (connection != null) try { connection.close(); } catch (SQLException ignored) {}
            throw new IllegalStateException("元库连接或锁等待超时", e);
        }
    }
    /** Retention and the last-owner transition must be atomic with respect to one another. */
    public synchronized void retain() {
        if (closeRequested) throw new IllegalStateException("元库仓库已关闭");
        owners++;
    }
    public synchronized void release() {
        if (owners <= 0) throw new IllegalStateException("元库仓库没有可释放的持有者");
        if (--owners == 0) close();
    }
    /** Explicit close rejects future owners; existing owners keep their pools until their last release. */
    public synchronized void close() {
        closeRequested = true;
        if (owners > 0 || poolsClosed) return;
        poolsClosed = true;
        try { readers.close(); } finally { writers.close(); }
    }
    private synchronized void requireOpen() {
        if (poolsClosed) throw new IllegalStateException("元库仓库已关闭");
    }
    /** One MVCC snapshot of the active revision, without hydrating or locking the whole catalog. */
    @Override public ObjectNode readSource(String id) {
        requireOpen();
        UUID sourceId;
        try { sourceId = UUID.fromString(id); }
        catch (IllegalArgumentException | NullPointerException error) { throw RuleException.notFound("数据源不存在"); }
        String query = """
                SELECT d.id::text, d.db_type, r.id, r.revision_no, r.host, r.port, r.database_name,
                    r.schema_name, r.username, r.options,
                    r.runtime_json->>'passwordCipher'
                FROM ly_datasource d
                LEFT JOIN ly_datasource_active a ON a.datasource_id=d.id
                LEFT JOIN ly_datasource_revision r ON r.id=a.revision_id AND r.datasource_id=d.id
                WHERE d.id=?
                """;
        if (!METADATA_SOURCE_READS.tryAcquire())
            throw new RuleException(429, "数据源配置正在读取，请稍后重试", null, null, null, null, "METADATA_BUSY");
        try (Connection connection = metadataSourceConnection(); PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setQueryTimeout(1);
            statement.setObject(1, sourceId);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw RuleException.notFound("数据源不存在");
                if (row.getObject(3) == null || row.getString(11) == null || row.getString(11).isBlank())
                    throw new RuleException(503, "无法读取数据源当前修订", null, null, null, null, "METADATA_UNAVAILABLE");
                return JSON.createObjectNode().put("id", row.getString(1)).put("dbType", row.getString(2))
                        .put("configVersion", row.getLong(4)).put("host", row.getString(5)).put("port", row.getInt(6))
                        .put("database", row.getString(7)).put("schema", row.getString(8)).put("username", row.getString(9))
                        .put("options", row.getString(10)).put("passwordCipher", row.getString(11));
            }
        } catch (SQLException error) { throw metadataSourceFailure(error); }
        finally { METADATA_SOURCE_READS.release(); }
    }

    private Connection metadataSourceConnection() throws SQLException {
        // Parse URL settings first, then override deadlines: URL query parameters otherwise win over Properties.
        var source = new org.postgresql.ds.PGSimpleDataSource();
        source.setUrl(readers.getJdbcUrl());
        source.setUser(readers.getUsername());
        source.setPassword(readers.getPassword());
        source.setConnectTimeout(3);
        source.setLoginTimeout(3);
        source.setSocketTimeout(4);
        source.setCancelSignalTimeout(1);
        source.setApplicationName("lingye-metadata-source");
        source.setReadOnly(true);
        source.setReadOnlyMode("always");
        String options = source.getOptions();
        source.setOptions((options == null || options.isBlank() ? "" : options + " ")
                + "-c statement_timeout=1000 -c lock_timeout=250 -c idle_in_transaction_session_timeout=2000");
        return source.getConnection();
    }

    private static RuleException metadataSourceFailure(SQLException error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLTimeoutException || cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.util.concurrent.TimeoutException
                    || cause instanceof SQLException sql && ("57014".equals(sql.getSQLState()) || "55P03".equals(sql.getSQLState())
                    || "08001".equals(sql.getSQLState()) && org.postgresql.util.GT.tr("Connection attempt timed out.").equals(sql.getMessage()))) {
                return new RuleException(504, "读取数据源配置超时，请稍后重试", null, null, null, null, "METADATA_TIMEOUT");
            }
        }
        return new RuleException(503, "无法读取数据源配置，请稍后重试", null, null, null, null, "METADATA_UNAVAILABLE");
    }

    public static UUID key(String raw) { return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8)); }
    public static UUID sourceRevision(JsonNode source) { return key(source.path("id").asString()+"@"+source.path("configVersion").asLong(1)); }
    private static UUID uuid(JsonNode node, String field) { String raw=node.path(field).asString(""); return raw.isBlank()?null:UUID.fromString(raw); }
    private static String str(JsonNode node,String key,String fallback){return node.path(key).asString(fallback);}
    private static String requestPath(String appCode, JsonNode snapshot) {
        return com.lingye.server.contract.EndpointRoutePolicy.requestPath(appCode, str(snapshot,"pathMode","prefixed"), str(snapshot,"path","/"));
    }

    private static final class Transaction implements Session {
        private final Connection c;
        private boolean committed;
        Transaction(Connection c, boolean readOnly) throws SQLException {
            this.c=c;
            c.setReadOnly(readOnly);
            c.setTransactionIsolation(readOnly ? Connection.TRANSACTION_REPEATABLE_READ : Connection.TRANSACTION_READ_COMMITTED);
            c.setAutoCommit(false);
            try(var s=c.createStatement()) {
                s.execute("SET LOCAL statement_timeout = '5s'");
                s.execute("SET LOCAL lock_timeout = '1s'");
                s.execute("SET LOCAL idle_in_transaction_session_timeout = '10s'");
                if (!readOnly) s.execute("SELECT pg_advisory_xact_lock(721906124111)");
            }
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
        /** Published calls never hydrate unrelated drafts, revision histories or SQL assets. */
        public ObjectNode readInvocation(String method, String path) {
            ObjectNode root = JSON.createObjectNode().put("schemaVersion", 2);
            var apps = root.putArray("apps");
            var endpoints = root.putArray("endpoints");
            var sources = root.putArray("sources");
            Set<String> appIds = new HashSet<>(), sourceIds = new HashSet<>();
            try (var query = c.prepareStatement("""
                    SELECT to_jsonb(a)::text,e.id,e.name,e.created_at,e.row_version,
                           ar.snapshot_json::text,to_jsonb(r)::text,ar.method,ar.path_normalized,ar.request_path
                      FROM ly_active_route ar
                      JOIN ly_endpoint e ON e.id=ar.endpoint_id
                      JOIN ly_app a ON a.id=e.app_id
                      JOIN ly_endpoint_revision r ON r.id=ar.revision_id
                     WHERE ar.request_path=? ORDER BY ar.method,e.id
                    """)) {
                query.setString(1, path);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        ObjectNode app = invocationApp(JSON.readTree(rows.getString(1)));
                        if (appIds.add(app.path("id").asString())) apps.add(app);
                        ObjectNode snapshot = (ObjectNode) JSON.readTree(rows.getString(6));
                        JsonNode revision = JSON.readTree(rows.getString(7));
                        overlayRevision(snapshot, revision);
                        snapshot.put("method", rows.getString(8)).put("path", rows.getString(9));
                        if (!snapshot.has("revisionNumber") && revision.path("runtime_json").has("revisionNumber"))
                            snapshot.set("revisionNumber", revision.path("runtime_json").get("revisionNumber"));
                        if (!requestPath(app.path("code").asString(), snapshot).equals(rows.getString(10)))
                            throw new IllegalStateException("生效路由路径不一致：endpoint=" + rows.getString(2));
                        ObjectNode endpoint = snapshot.deepCopy();
                        endpoint.put("id", rows.getString(2)).put("appId", app.path("id").asString())
                                .put("name", rows.getString(3)).put("createdAt", rows.getString(4))
                                .put("rowVersion", rows.getLong(5)).put("published", true);
                        endpoint.set("publishedSnapshot", snapshot);
                        endpoint.set("publishedStamp", snapshot.get("stamp"));
                        endpoint.set("publishedRevisionId", snapshot.get("revisionId"));
                        if (snapshot.has("revisionNumber")) endpoint.set("publishedRevisionNumber", snapshot.get("revisionNumber"));
                        endpoint.remove("revisionHistory");
                        endpoints.add(endpoint);
                        String sourceId = snapshot.path("datasourceId").asString("");
                        if (!sourceId.isBlank() && !snapshot.path("frozenSource").isObject() && sourceIds.add(sourceId)) {
                            JsonNode source = invocationSource(UUID.fromString(sourceId));
                            if (source != null) sources.add(source);
                        }
                    }
                }
                if (endpoints.isEmpty()) {
                    // Preserve the existing unpublished-route response without scanning the whole catalog.
                    try (var drafts = c.prepareStatement("""
                            SELECT to_jsonb(a)::text,e.id,e.name,e.created_at,d.runtime_json::text
                              FROM ly_endpoint_draft_state d JOIN ly_endpoint e ON e.id=d.endpoint_id
                              JOIN ly_app a ON a.id=e.app_id
                             WHERE (CASE WHEN d.path_mode='custom' THEN d.path ELSE '/api/open/'||a.code||d.path END)=?
                               AND NOT EXISTS (SELECT 1 FROM ly_active_route ar WHERE ar.endpoint_id=e.id)
                            """)) {
                        drafts.setString(1, path);
                        try (var rows = drafts.executeQuery()) {
                            while (rows.next()) {
                                ObjectNode app = invocationApp(JSON.readTree(rows.getString(1)));
                                if (appIds.add(app.path("id").asString())) apps.add(app);
                                ObjectNode endpoint = (ObjectNode) JSON.readTree(rows.getString(5));
                                endpoint.put("id", rows.getString(2)).put("appId", app.path("id").asString())
                                        .put("name", rows.getString(3)).put("createdAt", rows.getString(4)).put("published", false);
                                endpoint.remove("publishedSnapshot"); endpoint.remove("revisionHistory");
                                endpoints.add(endpoint);
                            }
                        }
                    }
                }
                return root;
            } catch (Exception error) { throw failure(error); }
        }
        @Override public Map<String, ObjectNode> readInvocationBuckets() {
            Map<String, ObjectNode> result = new LinkedHashMap<>();
            try (var query = c.createStatement(); var rows = query.executeQuery("""
                    SELECT DISTINCT request_path FROM ly_active_route
                    UNION
                    SELECT DISTINCT CASE WHEN d.path_mode='custom' THEN d.path ELSE '/api/open/'||a.code||d.path END
                      FROM ly_endpoint_draft_state d JOIN ly_endpoint e ON e.id=d.endpoint_id JOIN ly_app a ON a.id=e.app_id
                     WHERE NOT EXISTS (SELECT 1 FROM ly_active_route ar WHERE ar.endpoint_id=e.id)
                    """)) {
                while (rows.next()) {
                    String path = rows.getString(1);
                    if (path != null && !path.isBlank()) result.put(path, readInvocation("", path));
                }
                return result;
            } catch (Exception error) { throw failure(error); }
        }
        private static ObjectNode invocationApp(JsonNode row) {
            return JSON.createObjectNode().put("id", row.path("id").asString()).put("name", row.path("name").asString())
                    .put("code", row.path("code").asString()).put("createdAt", row.path("created_at").asString())
                    .put("updatedAt", row.path("updated_at").asString()).put("rowVersion", row.path("row_version").asLong(1));
        }
        private JsonNode invocationSource(UUID id) throws Exception {
            JsonNode row = one("SELECT to_jsonb(d)::text FROM ly_datasource d WHERE id=?", id);
            if (row == null) return null;
            ObjectNode source = ((ObjectNode) row.path("runtime_json")).deepCopy();
            source.set("rowVersion", row.get("row_version"));
            JsonNode revision = one("SELECT to_jsonb(r)::text FROM ly_datasource_active a JOIN ly_datasource_revision r ON r.id=a.revision_id WHERE a.datasource_id=?", id);
            if (revision == null) throw new IllegalStateException("数据源生效修订缺失");
            for (var field : Map.of("host","host","port","port","database","database_name","schema","schema_name","username","username","options","options","configVersion","revision_no").entrySet())
                source.set(field.getKey(), revision.get(field.getValue()));
            if (revision.path("runtime_json").has("passwordCipher")) source.set("passwordCipher", revision.path("runtime_json").get("passwordCipher"));
            return source;
        }
        private void readEntities(ObjectNode root,String field,String table) throws Exception {
            var items=root.putArray(field);
            try(var s=c.createStatement();var r=s.executeQuery("SELECT runtime_json::text,row_version FROM "+table+" ORDER BY created_at,id")) {
                while(r.next()) {String json=r.getString(1); if(json==null) throw new IllegalStateException("元库含旧迁移记录，请使用安全迁移重建到空目标库"); ObjectNode entity=(ObjectNode)JSON.readTree(json); entity.put("rowVersion",r.getLong(2)); items.add(entity);}
            }
        }
        private static final Map<String,String> CONFIG_COLUMNS = Map.ofEntries(
            Map.entry("method","method"),Map.entry("path","path"),Map.entry("contentType","content_type"),
            Map.entry("sql","sql_text"),Map.entry("params","params_json"),Map.entry("datasourceId","datasource_id"),
            Map.entry("timeoutSec","timeout_sec"),Map.entry("maxReturnRows","max_return_rows"),Map.entry("maxAffectedRows","max_affected_rows"),
            Map.entry("responseShape","response_shape"),Map.entry("responseTemplate","response_template"),
            Map.entry("successCode","success_code"),Map.entry("successMessage","success_message"),Map.entry("failureCode","failure_code"),Map.entry("failureMessage","failure_message"),
            Map.entry("mode","mode"),Map.entry("workflow","workflow_json"),Map.entry("responseEncoding","response_encoding"),
            Map.entry("pathMode","path_mode"),Map.entry("successHttpStatus","success_http_status"),Map.entry("transport","transport"));
        private void overlayRevision(ObjectNode target, JsonNode row) {
            target.put("responseScript",row.path("runtime_json").path("responseScript").asString(""));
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
                JsonNode draft=one("SELECT to_jsonb(s)::text FROM ly_endpoint_draft_state s WHERE s.endpoint_id=?",id);
                if(draft==null) draft=one("SELECT to_jsonb(r)::text FROM ly_endpoint_draft d JOIN ly_endpoint_revision r ON r.id=d.revision_id WHERE d.endpoint_id=?",id);
                if(draft==null)throw new IllegalStateException("接口草稿修订缺失");
                overlayRevision(ep,draft);
                if(draft.path("runtime_json").has("revisionId"))ep.set("revisionId",draft.path("runtime_json").get("revisionId"));
                if(draft.path("runtime_json").has("revisionNumber"))ep.set("revisionNumber",draft.path("runtime_json").get("revisionNumber"));
                if(draft.path("runtime_json").has("revisionSeq"))ep.set("revisionSeq",draft.path("runtime_json").get("revisionSeq"));
                if(draft.path("runtime_json").has("testedRevisionNumber"))ep.set("testedRevisionNumber",draft.path("runtime_json").get("testedRevisionNumber"));
                if(draft.path("runtime_json").has("publishedRevisionNumber"))ep.set("publishedRevisionNumber",draft.path("runtime_json").get("publishedRevisionNumber"));
                JsonNode entity=one("SELECT to_jsonb(e)::text FROM ly_endpoint e WHERE id=?",id);
                ep.set("name",entity.get("name"));ep.set("rowVersion",entity.get("row_version"));
                for(JsonNode h:ep.path("revisionHistory")) {
                    JsonNode row=one("SELECT to_jsonb(r)::text FROM ly_endpoint_revision r WHERE endpoint_id=? AND runtime_json->>'revisionId'=? ORDER BY revision_no LIMIT 1",id,str(h,"revisionId",""));
                    if(row!=null){
                        overlayRevision((ObjectNode)h,row);
                        if(row.path("runtime_json").has("revisionNumber"))((ObjectNode)h).set("revisionNumber",row.path("runtime_json").get("revisionNumber"));
                    }
                }
                JsonNode route=one("SELECT to_jsonb(a)::text FROM ly_active_route a WHERE endpoint_id=?",id);
                if(route==null) {
                    if(ep.path("published").asBoolean(false)){ep.put("published",false);ep.remove("publishedSnapshot");ep.putNull("publishedAt");ep.putNull("publishedStamp");ep.putNull("publishedRevisionId");ep.putNull("publishedRevisionNumber");}
                } else {
                    ObjectNode snapshot=((ObjectNode)route.path("snapshot_json")).deepCopy();
                    JsonNode published=one("SELECT to_jsonb(r)::text FROM ly_endpoint_revision r WHERE id=?",UUID.fromString(route.path("revision_id").asString()));
                    overlayRevision(snapshot,published);snapshot.set("method",route.get("method"));snapshot.set("path",route.get("path_normalized"));
                    String appCode="";
                    for(JsonNode app:root.path("apps"))if(str(app,"id","").equals(str(ep,"appId","")))appCode=str(app,"code","");
                    String expectedPath=requestPath(appCode,snapshot);
                    if(!expectedPath.equals(str(route,"request_path",""))) {
                        throw new IllegalStateException("生效路由路径不一致：endpoint="+id+", stored="+str(route,"request_path","")+", expected="+expectedPath);
                    }
                    if(!snapshot.has("revisionNumber") && published.path("runtime_json").has("revisionNumber"))snapshot.set("revisionNumber",published.path("runtime_json").get("revisionNumber"));
                    ep.put("published",true);ep.set("publishedSnapshot",snapshot);ep.set("publishedStamp",snapshot.get("stamp"));ep.set("publishedRevisionId",snapshot.get("revisionId"));
                    if(snapshot.has("revisionNumber"))ep.set("publishedRevisionNumber",snapshot.get("revisionNumber"));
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
                    exec("INSERT INTO ly_app(id,name,code,row_version,runtime_json) VALUES (?,?,?,?,?::jsonb) ON CONFLICT(id) DO UPDATE SET name=excluded.name,code=excluded.code,row_version=excluded.row_version,runtime_json=excluded.runtime_json,updated_at=now()",uuid(app,"id"),str(app,"name",""),str(app,"code",""),app.path("rowVersion").asLong(1),app.toString());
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
                    exec("UPDATE ly_endpoint_draft_state SET datasource_id=NULL,datasource_rev_id=NULL WHERE datasource_id=?",id);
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
            exec("DELETE FROM ly_endpoint_draft_state WHERE endpoint_id=?",id);
            exec("DELETE FROM ly_endpoint_draft WHERE endpoint_id=?",id);exec("DELETE FROM ly_endpoint WHERE id=?",id);
        }
        private UUID persistedSourceRevision(JsonNode source)throws SQLException {
            try (var query=c.prepareStatement("SELECT id FROM ly_datasource_revision WHERE datasource_id=? AND revision_no=?")) {
                query.setObject(1,uuid(source,"id"));
                query.setLong(2,source.path("configVersion").asLong(1));
                try (var rows=query.executeQuery()) {
                    if(rows.next()) return rows.getObject(1,UUID.class);
                }
            }
            return sourceRevision(source);
        }
        private void saveSource(JsonNode src)throws SQLException {
            UUID id=uuid(src,"id"),rev=persistedSourceRevision(src),cred=key(rev+":credential");
            exec("INSERT INTO ly_credential(id,kind,name,secret_ref) VALUES (?,'db_password',?,?) ON CONFLICT(id) DO NOTHING",cred,"ds-"+rev,"meta-revision:"+rev);
            exec("INSERT INTO ly_datasource(id,name,db_type,row_version,runtime_json) VALUES (?,?,?,?,?::jsonb) ON CONFLICT(id) DO UPDATE SET name=excluded.name,db_type=excluded.db_type,row_version=excluded.row_version,runtime_json=excluded.runtime_json,updated_at=now()",id,str(src,"name",""),str(src,"dbType","postgresql"),src.path("rowVersion").asLong(1),src.toString());
            exec("INSERT INTO ly_datasource_revision(id,datasource_id,revision_no,host,port,database_name,schema_name,username,options,credential_id,status,runtime_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?::jsonb) ON CONFLICT(id) DO NOTHING",rev,id,src.path("configVersion").asLong(1),str(src,"host",""),src.path("port").asInt(5432),str(src,"database",""),str(src,"schema","public"),str(src,"username",""),str(src,"options",""),cred,str(src,"status","untested"),src.toString());
            exec("INSERT INTO ly_datasource_active(datasource_id,revision_id) VALUES (?,?) ON CONFLICT(datasource_id) DO UPDATE SET revision_id=excluded.revision_id,updated_at=now()",id,rev);
        }
        private void saveEndpoint(JsonNode ep,JsonNode root,Map<String,JsonNode> sources)throws SQLException {
            UUID id=uuid(ep,"id"),app=uuid(ep,"appId");
            exec("INSERT INTO ly_endpoint(id,app_id,name,row_version,runtime_json) VALUES (?,?,?,?,?::jsonb) ON CONFLICT(id) DO UPDATE SET name=excluded.name,row_version=excluded.row_version,runtime_json=excluded.runtime_json,updated_at=now()",id,app,str(ep,"name",""),ep.path("rowVersion").asLong(1),ep.toString());
            for(JsonNode history:ep.path("revisionHistory")){UUID r=saveRevision(id,history,sources);saveReferences(id,r,ep,history,root);}
            saveDraft(id,ep,sources,root);
            if(ep.path("testedAt").isString() && !ep.path("testedAt").asString().isBlank()) {
                UUID test=key(id+":test:"+str(ep,"testedAt",""));
                UUID logical=uuid(ep,"revisionId"); if(logical==null) logical=key(id+":draft");
                exec("INSERT INTO ly_test_run(id,revision_id,logical_revision_id,endpoint_id,outcome,transaction_status,message,output_fields_json) VALUES (?,NULL,?,?,?,'unknown',?,?::jsonb) ON CONFLICT(id) DO NOTHING",test,logical,id,str(ep,"testStatus","untested"),str(ep,"lastTest",""),ep.path("outputFields").isArray()?ep.path("outputFields").toString():"[]");
            }
            if(!ep.path("published").asBoolean(false)){exec("DELETE FROM ly_active_route WHERE endpoint_id=?",id);return;}
            JsonNode snap=ep.path("publishedSnapshot").isObject()?ep.path("publishedSnapshot"):ep;
            UUID revision=saveRevision(id,snap,sources);saveReferences(id,revision,ep,snap,root);
            UUID release=key(id+":release:"+revision+":"+str(ep,"publishedAt",""));
            UUID test=key(release+":proof");
            exec("INSERT INTO ly_test_run(id,revision_id,logical_revision_id,endpoint_id,outcome,transaction_status,message) VALUES (?,?,?,?,?,'unknown',?) ON CONFLICT(id) DO NOTHING",test,revision,uuid(snap,"revisionId"),id,str(ep,"testStatus","migrated_needs_retest"),"发布快照对应的历史测试证明");
            exec("INSERT INTO ly_release(id,endpoint_id,revision_id,test_run_id,action,result) VALUES (?,?,?,?,'publish','success') ON CONFLICT(id) DO NOTHING",release,id,revision,test);
            String appCode="";for(JsonNode a:root.path("apps"))if(uuid(a,"id").equals(app))appCode=str(a,"code","");
            String configured=str(snap,"path","/");
            String requestPath=requestPath(appCode,snap);
            exec("DELETE FROM ly_active_route WHERE endpoint_id=?",id);
            exec("INSERT INTO ly_active_route(id,app_id,app_code,method,path_normalized,endpoint_id,release_id,revision_id,snapshot_json,request_path) VALUES (?,?,?,?,?,?,?,?,?::jsonb,?)",key(id+":route"),app,appCode,str(snap,"method","POST"),configured,id,release,revision,snap.toString(),requestPath);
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
        /** Configuration identity only. Omits the endpoint envelope so snapshots do not nest revisionHistory. */
        private ObjectNode configSnapshot(JsonNode n) {
            ObjectNode copy=JSON.createObjectNode();
            for(String field:List.of("revisionId","revisionNumber","revisionSeq","testedRevisionNumber","publishedRevisionNumber","mode","workflow","responseMapping","frozenWorkflow","frozenSource","method","path","pathMode","successHttpStatus","transport","contentType","datasourceId","sql","params","timeoutSec","maxReturnRows","maxAffectedRows","responseEncoding","responseShape","responseTemplate","responseScript","successCode","successMessage","failureCode","failureMessage","jsonExample","stamp"))
                if(n.has(field) && !n.get(field).isNull()) copy.set(field, n.get(field).deepCopy());
            if(copy.path("responseScript").asString().isBlank()) copy.remove("responseScript");
            return copy;
        }
        /** Stable across reload. Hydration turns a null workflow into {} and jsonb reorders object keys. */
        private String fingerprint(JsonNode node) { return key(canonical(node).toString()).toString(); }
        private JsonNode canonical(JsonNode node) {
            if(node==null || node.isNull() || node.isMissingNode()) return JSON.nullNode();
            if(node.isObject()) {
                List<String> names=new ArrayList<>();
                for(var entry:node.properties()) names.add(entry.getKey());
                Collections.sort(names);
                ObjectNode out=JSON.createObjectNode();
                for(String name:names) {
                    JsonNode child=node.get(name);
                    if(child==null || child.isNull() || child.isMissingNode()) continue;
                    JsonNode normalized=canonical(child);
                    if(normalized.isObject() && normalized.isEmpty()) continue;
                    out.set(name, normalized);
                }
                return out;
            }
            if(node.isArray()) {
                var out=JSON.createArrayNode();
                for(JsonNode child:node) out.add(child==null || child.isNull() ? JSON.nullNode() : canonical(child));
                return out;
            }
            return node;
        }
        private void saveDraft(UUID ep,JsonNode endpoint,Map<String,JsonNode> sources,JsonNode root)throws SQLException {
            ObjectNode n=configSnapshot(endpoint);
            UUID revision=uuid(n,"revisionId"); if(revision==null) revision=key(ep+":draft");
            UUID ds=uuid(n,"datasourceId"), dsRev=null;
            if(ds!=null){JsonNode src=n.path("frozenSource").isObject()?n.path("frozenSource"):sources.get(ds.toString()); if(src!=null){saveSourceRevisionOnly(src); dsRev=persistedSourceRevision(src);}}
            long revisionNo=n.path("revisionNumber").asLong(1); if(revisionNo<1) revisionNo=1;
            exec("""
                INSERT INTO ly_endpoint_draft_state(endpoint_id,revision_id,revision_no,method,path,content_type,sql_text,params_json,response_shape,response_template,success_code,success_message,failure_code,failure_message,datasource_id,datasource_rev_id,timeout_sec,max_return_rows,max_affected_rows,config_fingerprint,runtime_json,mode,workflow_json,response_encoding,path_mode,success_http_status,transport)
                VALUES (?,?,?,?,?,?,?,?::jsonb,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?,?::jsonb,?,?,?,?)
                ON CONFLICT(endpoint_id) DO UPDATE SET revision_id=excluded.revision_id,revision_no=excluded.revision_no,method=excluded.method,path=excluded.path,content_type=excluded.content_type,sql_text=excluded.sql_text,params_json=excluded.params_json,response_shape=excluded.response_shape,response_template=excluded.response_template,success_code=excluded.success_code,success_message=excluded.success_message,failure_code=excluded.failure_code,failure_message=excluded.failure_message,datasource_id=excluded.datasource_id,datasource_rev_id=excluded.datasource_rev_id,timeout_sec=excluded.timeout_sec,max_return_rows=excluded.max_return_rows,max_affected_rows=excluded.max_affected_rows,config_fingerprint=excluded.config_fingerprint,runtime_json=excluded.runtime_json,mode=excluded.mode,workflow_json=excluded.workflow_json,response_encoding=excluded.response_encoding,path_mode=excluded.path_mode,success_http_status=excluded.success_http_status,transport=excluded.transport,updated_at=now()
                """,ep,revision,revisionNo,str(n,"method","POST"),str(n,"path","/"),str(n,"contentType","application/json"),str(n,"sql",""),n.path("params").isArray()?n.path("params").toString():"[]",str(n,"responseShape","rows"),str(n,"responseTemplate",""),str(n,"successCode","0000"),str(n,"successMessage","成功"),str(n,"failureCode","9999"),str(n,"failureMessage","失败"),ds,dsRev,n.path("timeoutSec").asInt(5),n.path("maxReturnRows").asInt(1000),n.path("maxAffectedRows").asInt(1),fingerprint(n),n.toString(),str(n,"mode","script"),n.path("workflow").isObject()?n.path("workflow").toString():"{}",str(n,"responseEncoding","legacy"),str(n,"pathMode","prefixed"),n.path("successHttpStatus").asInt(200),com.lingye.server.http.EndpointTransport.stored(n));
            exec("INSERT INTO ly_endpoint_draft(endpoint_id,revision_id,row_version) VALUES (?,?,?) ON CONFLICT(endpoint_id) DO UPDATE SET revision_id=excluded.revision_id,row_version=excluded.row_version,updated_at=now()",ep,revision,endpoint.path("rowVersion").asLong(1));
            // Draft refs are replaceable. Rows whose revision_id is an immutable snapshot stay.
            exec("DELETE FROM ly_endpoint_sql_ref WHERE endpoint_id=? AND revision_id NOT IN (SELECT id FROM ly_endpoint_revision WHERE endpoint_id=?)",ep,ep);
            saveReferences(ep,revision,endpoint,endpoint,root);
        }
        /** Legacy effective responses can share a logical id with a different historical configuration. */
        private ObjectNode snapshotConfiguration(JsonNode node) {
            ObjectNode config=configSnapshot(node);
            for(String field:List.of("revisionId","revisionNumber","revisionSeq","testedRevisionNumber","publishedRevisionNumber","stamp","frozenSource")) config.remove(field);
            if(!config.has("mode")) config.put("mode","script");
            if(!config.has("pathMode")) config.put("pathMode","prefixed");
            if(!config.has("successHttpStatus")) config.put("successHttpStatus",200);
            config.put("transport", com.lingye.server.http.EndpointTransport.stored(config));
            if(!config.has("jsonExample")) config.put("jsonExample","");
            return config;
        }
        private UUID saveRevision(UUID ep,JsonNode raw,Map<String,JsonNode> sources)throws SQLException {
            JsonNode n=configSnapshot(raw);
            UUID revision=uuid(n,"revisionId");if(revision==null)revision=key(ep+":legacy:"+n.toString());
            UUID ds=uuid(n,"datasourceId"),dsRev=null;
            if(ds!=null){JsonNode src=n.path("frozenSource").isObject()?n.path("frozenSource"):sources.get(ds.toString());if(src!=null){saveSourceRevisionOnly(src);dsRev=persistedSourceRevision(src);}}
            // Reuse retained ids only when both frozen source and immutable configuration match.
            String contentFingerprint=fingerprint(snapshotConfiguration(n));
            boolean differentLegacyConfig=false;
            try (var query=c.prepareStatement("SELECT to_jsonb(r)::text FROM ly_endpoint_revision r WHERE endpoint_id=? AND runtime_json->>'revisionId'=? AND datasource_id IS NOT DISTINCT FROM ? AND datasource_rev_id IS NOT DISTINCT FROM ? ORDER BY revision_no")) {
                query.setObject(1,ep);
                query.setString(2,str(n,"revisionId",""));
                query.setObject(3,ds);
                query.setObject(4,dsRev);
                try (var rows=query.executeQuery()) {
                    while(rows.next()) {
                        JsonNode row=JSON.readTree(rows.getString(1));
                        ObjectNode existing=((ObjectNode)row.path("runtime_json")).deepCopy();
                        overlayRevision(existing,row);
                        if(contentFingerprint.equals(fingerprint(snapshotConfiguration(existing)))) return uuid(row,"id");
                        differentLegacyConfig=true;
                    }
                }
            }
            if (n.path("frozenSource").isObject() && dsRev != null) revision=key(revision+":source:"+dsRev);
            if(differentLegacyConfig) revision=key(revision+":config:"+contentFingerprint);
            exec("""
                INSERT INTO ly_endpoint_revision(id,endpoint_id,revision_no,method,path,content_type,sql_text,params_json,response_shape,response_template,success_code,success_message,failure_code,failure_message,datasource_id,datasource_rev_id,timeout_sec,max_return_rows,max_affected_rows,config_fingerprint,runtime_json,mode,workflow_json,response_encoding,path_mode,success_http_status,transport)
                VALUES (?,?,(SELECT coalesce(max(revision_no),0)+1 FROM ly_endpoint_revision WHERE endpoint_id=?),?,?,?,?,?::jsonb,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?,?::jsonb,?,?,?,?) ON CONFLICT(id) DO NOTHING
                """,revision,ep,ep,str(n,"method","POST"),str(n,"path","/"),str(n,"contentType","application/json"),str(n,"sql",""),n.path("params").isArray()?n.path("params").toString():"[]",str(n,"responseShape","rows"),str(n,"responseTemplate",""),str(n,"successCode","0000"),str(n,"successMessage","成功"),str(n,"failureCode","9999"),str(n,"failureMessage","失败"),ds,dsRev,n.path("timeoutSec").asInt(5),n.path("maxReturnRows").asInt(1000),n.path("maxAffectedRows").asInt(1),key(n.toString()).toString(),n.toString(),str(n,"mode","script"),n.path("workflow").isObject()?n.path("workflow").toString():"{}",str(n,"responseEncoding","legacy"),str(n,"pathMode","prefixed"),n.path("successHttpStatus").asInt(200),com.lingye.server.http.EndpointTransport.stored(n));
            return revision;
        }
        private void saveSourceRevisionOnly(JsonNode src)throws SQLException {
            UUID id=uuid(src,"id"),rev=persistedSourceRevision(src),cred=key(rev+":credential");
            exec("INSERT INTO ly_credential(id,kind,name,secret_ref) VALUES (?,'db_password',?,?) ON CONFLICT(id) DO NOTHING",cred,"ds-"+rev,"meta-revision:"+rev);
            exec("INSERT INTO ly_datasource_revision(id,datasource_id,revision_no,host,port,database_name,schema_name,username,options,credential_id,status,runtime_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?::jsonb) ON CONFLICT(id) DO NOTHING",rev,id,src.path("configVersion").asLong(1),str(src,"host",""),src.path("port").asInt(5432),str(src,"database",""),str(src,"schema","public"),str(src,"username",""),str(src,"options",""),cred,str(src,"status","untested"),src.toString());
        }
        private void exec(String sql,Object...args)throws SQLException {try(var s=c.prepareStatement(sql)){for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);s.executeUpdate();}}
        @Override public void enqueueRouteCacheSync(String token) {
            try { exec("INSERT INTO ly_route_cache_sync(singleton,mutation_token) VALUES (true,?) ON CONFLICT (singleton) DO UPDATE SET mutation_token=EXCLUDED.mutation_token,requested_at=clock_timestamp()", UUID.fromString(token)); }
            catch (SQLException error) { throw failure(error); }
        }
        @Override public boolean routeCacheSyncPending() {
            try (var statement=c.createStatement(); var result=statement.executeQuery("SELECT EXISTS(SELECT 1 FROM ly_route_cache_sync)")) {
                result.next(); return result.getBoolean(1);
            } catch (SQLException error) { throw failure(error); }
        }
        @Override public void acknowledgeRouteCacheSync() {
            try { exec("DELETE FROM ly_route_cache_sync"); }
            catch (SQLException error) { throw failure(error); }
        }
        public void commit(){try{c.commit();committed=true;}catch(SQLException e){throw failure(e);}}
        public void close(){try{if(!committed)c.rollback();}catch(SQLException ignored){}finally{try{c.close();}catch(SQLException ignored){}}}
        private RuntimeException failure(Exception e){if(e instanceof SQLException s && "23505".equals(s.getSQLState()))return uniqueConflict(s);return new IllegalStateException("元库事务失败",e);}
    }

    /** 唯一约束冲突：按约束名给出可读原因；错误码不用 VERSION_CONFLICT，免得被当成“别人改过配置”的版本冲突。 */
    static RuleException uniqueConflict(SQLException e) {
        String constraint = e instanceof org.postgresql.util.PSQLException p && p.getServerErrorMessage() != null
                ? p.getServerErrorMessage().getConstraint() : null;
        String message = switch (constraint == null ? "" : constraint) {
            case "uq_ly_endpoint_app_name" -> "本应用已有同名接口，请换一个名称";
            case "uq_ly_datasource_name" -> "已有同名数据源，请换一个名称";
            case "uq_ly_active_route", "uq_ly_active_route_method_request_path" -> "已有已发布接口占用相同的请求方法和路径";
            default -> "配置或路由冲突";
        };
        return new RuleException(409, message, null, null, null, null, "UNIQUE_CONFLICT");
    }
}
