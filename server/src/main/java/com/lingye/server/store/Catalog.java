package com.lingye.server.store;

import com.lingye.server.RuleException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

public final class Catalog {
    public final List<Source> sources = new ArrayList<>();
    public final List<Api> apis = new ArrayList<>();
    public final Map<String, Proof> proofs = new LinkedHashMap<>();

    public record Source(String id, String name, String dbType, String host, int port, String database, String schema,
                         String username, String passwordCipher, Map<String, String> options, boolean connected,
                         String fingerprint, String testedVersion, int testedMajor) {}

    public record Api(String id, String name, String path, String method, String contentType, String datasourceId,
                      List<Map<String, Object>> parameters, String exampleJson, String sql, int timeoutSeconds,
                      int maxRows, int maxAffectedRows, boolean tested, boolean published, String outputsJson) {}

    public record Proof(String fingerprint, String passwordCipher, int major, String version, boolean live) {}

    public static String newId() { return UUID.randomUUID().toString(); }

    public static final class FileCatalog {
        private final Path file;
        private final ObjectMapper mapper = new ObjectMapper();

        public FileCatalog(Path file) { this.file = file; }

        public void load(Catalog catalog) {
            try {
                if (!Files.exists(file)) return;
                var root = mapper.readTree(Files.readString(file));
                catalog.sources.clear();
                catalog.apis.clear();
                if (root.path("sources").isArray()) {
                    for (var node : root.path("sources")) {
                        Map<String, String> options = new LinkedHashMap<>();
                        node.path("options").properties().forEach(entry -> options.put(entry.getKey(), entry.getValue().asString()));
                        catalog.sources.add(new Source(
                                node.path("id").asString(), node.path("name").asString(), node.path("dbType").asString(),
                                node.path("host").asString(), node.path("port").asInt(), node.path("database").asString(),
                                node.path("schema").asString(), node.path("username").asString(), node.path("passwordCipher").asString(),
                                options, node.path("connected").asBoolean(), node.path("fingerprint").asString(),
                                node.path("testedVersion").asString(null), node.path("testedMajor").asInt()));
                    }
                }
                if (root.path("apis").isArray()) {
                    for (var node : root.path("apis")) {
                        List<Map<String, Object>> parameters = new ArrayList<>();
                        for (var param : node.path("parameters")) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            row.put("name", param.path("name").asString());
                            row.put("type", param.path("type").asString());
                            row.put("required", param.path("required").asBoolean());
                            parameters.add(row);
                        }
                        catalog.apis.add(new Api(
                                node.path("id").asString(), node.path("name").asString(), node.path("path").asString(),
                                node.path("method").asString(), node.path("contentType").asString(),
                                node.path("datasourceId").isNull() ? null : node.path("datasourceId").asString(),
                                parameters, node.path("exampleJson").isNull() ? null : node.path("exampleJson").asString(),
                                node.path("sql").asString(), node.path("timeoutSeconds").asInt(), node.path("maxRows").asInt(),
                                node.path("maxAffectedRows").asInt(), node.path("tested").asBoolean(), node.path("published").asBoolean(),
                                node.path("outputsJson").isNull() ? null : node.path("outputsJson").asString()));
                    }
                }
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw RuleException.bad("配置库无法读取");
            }
        }

        public void save(Catalog catalog) {
            try {
                if (file.getParent() != null) Files.createDirectories(file.getParent());
                ObjectNode root = mapper.createObjectNode();
                ArrayNode sources = root.putArray("sources");
                for (Source source : catalog.sources) {
                    ObjectNode node = sources.addObject();
                    node.put("id", source.id());
                    node.put("name", source.name());
                    node.put("dbType", source.dbType());
                    node.put("host", source.host());
                    node.put("port", source.port());
                    node.put("database", source.database());
                    node.put("schema", source.schema());
                    node.put("username", source.username());
                    node.put("passwordCipher", source.passwordCipher());
                    ObjectNode options = node.putObject("options");
                    source.options().forEach(options::put);
                    node.put("connected", source.connected());
                    node.put("fingerprint", source.fingerprint());
                    if (source.testedVersion() != null) node.put("testedVersion", source.testedVersion());
                    node.put("testedMajor", source.testedMajor());
                }
                ArrayNode apis = root.putArray("apis");
                for (Api api : catalog.apis) {
                    ObjectNode node = apis.addObject();
                    node.put("id", api.id());
                    node.put("name", api.name());
                    node.put("path", api.path());
                    node.put("method", api.method());
                    node.put("contentType", api.contentType());
                    if (api.datasourceId() == null) node.putNull("datasourceId");
                    else node.put("datasourceId", api.datasourceId());
                    ArrayNode params = node.putArray("parameters");
                    for (Map<String, Object> param : api.parameters()) {
                        ObjectNode row = params.addObject();
                        row.put("name", String.valueOf(param.get("name")));
                        row.put("type", String.valueOf(param.get("type")));
                        row.put("required", Boolean.TRUE.equals(param.get("required")));
                    }
                    if (api.exampleJson() == null) node.putNull("exampleJson");
                    else node.put("exampleJson", api.exampleJson());
                    node.put("sql", api.sql());
                    node.put("timeoutSeconds", api.timeoutSeconds());
                    node.put("maxRows", api.maxRows());
                    node.put("maxAffectedRows", api.maxAffectedRows());
                    node.put("tested", api.tested());
                    node.put("published", api.published());
                    if (api.outputsJson() == null) node.putNull("outputsJson");
                    else node.put("outputsJson", api.outputsJson());
                }
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.writeString(tmp, mapper.writeValueAsString(root));
                Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                throw RuleException.bad("配置库无法保存");
            }
        }
    }
}
