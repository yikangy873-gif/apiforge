package com.lingye.server.datasource;

import com.lingye.server.RuleException;
import com.lingye.server.store.Catalog;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import tools.jackson.databind.ObjectMapper;

public final class DataSourceService {
    private static final Set<String> OPTION_KEYS = Set.of("sslmode", "connectTimeout", "socketTimeout", "ApplicationName", "tcpKeepAlive");
    private static final Set<String> SSL_MODES = Set.of("disable", "allow", "prefer", "require", "verify-ca", "verify-full");

    private final Catalog catalog;
    private final Catalog.FileCatalog files;
    private final SecretBox secrets;
    private final ConnectionTester tester;
    private final VersionRegistry versions;
    private final AuditLog audit;
    private final ObjectMapper mapper = new ObjectMapper();

    public DataSourceService(Catalog catalog, Catalog.FileCatalog files, SecretBox secrets, ConnectionTester tester, VersionRegistry versions, AuditLog audit) {
        this.catalog = catalog;
        this.files = files;
        this.secrets = secrets;
        this.tester = tester;
        this.versions = versions;
        this.audit = audit;
    }

    public record Draft(String name, String dbType, String host, int port, String database, String schema, String username, String password, Map<String, String> options) {}

    public Map<String, Object> test(String existingId, Draft draft, boolean passwordProvided) {
        String password = resolvePassword(existingId, draft, passwordProvided);
        Draft ready = normalized(draft, password);
        validate(ready);
        var probe = tester.test(new ConnectionTester.Request(ready.host(), ready.port(), ready.database(), ready.schema(), ready.username(), ready.password(), ready.options()));
        audit.add("datasource.test ok=" + probe.ok() + " host=" + ready.host() + " database=" + ready.database() + " user=" + ready.username() + (probe.ok() ? "" : " error=" + probe.error()));
        if (!probe.ok()) {
            RuleException error = RuleException.bad(probe.error() == null ? "连接失败" : probe.error());
            error.details.put("echo", echo(ready));
            throw error;
        }
        if (probe.major() < 12) throw RuleException.bad("数据库版本低于 PostgreSQL 12");
        if (probe.live()) versions.recordLive(probe.major());
        String fingerprint = fingerprint(ready);
        synchronized (catalog) {
            catalog.proofs.put(fingerprint, new Catalog.Proof(fingerprint, secrets.encrypt(ready.password()), probe.major(), probe.version(), probe.live()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("serverVersion", probe.version());
        body.put("major", probe.major());
        body.put("live", probe.live());
        body.put("compatible", probe.live() && versions.compatible(probe.major()));
        body.put("echo", echo(ready));
        body.put("note", probe.live() ? versions.explain(probe.major()) : "模拟连接成功，不会把未实际测试的版本标成兼容");
        return body;
    }

    public Map<String, Object> create(Draft draft) {
        Draft ready = normalized(draft, draft.password());
        if (ready.password() == null || ready.password().isEmpty()) throw RuleException.bad("密码不能为空");
        return persist(null, ready);
    }

    public Map<String, Object> update(String id, Draft draft, boolean passwordProvided) {
        synchronized (catalog) {
            Catalog.Source existing = require(id);
            String password = passwordProvided ? draft.password() : secrets.decrypt(existing.passwordCipher());
            Draft ready = normalized(draft, password);
            if (sameConnection(existing, ready) && existing.connected()) {
                Catalog.Source updated = new Catalog.Source(existing.id(), ready.name(), existing.dbType(), existing.host(), existing.port(), existing.database(), existing.schema(), existing.username(), existing.passwordCipher(), existing.options(), true, existing.fingerprint(), existing.testedVersion(), existing.testedMajor());
                replace(updated);
                files.save(catalog);
                audit.add("datasource.save id=" + id + " connected=true name-only");
                return view(updated);
            }
            return persist(existing.id(), ready);
        }
    }

    public Map<String, Object> get(String id) {
        synchronized (catalog) { return view(require(id)); }
    }

    public List<Map<String, Object>> list() {
        synchronized (catalog) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Catalog.Source source : catalog.sources) rows.add(view(source));
            return rows;
        }
    }

    public void delete(String id) {
        synchronized (catalog) {
            require(id);
            List<Map<String, Object>> refs = new ArrayList<>();
            for (Catalog.Api api : catalog.apis) {
                if (id.equals(api.datasourceId())) {
                    Map<String, Object> ref = new LinkedHashMap<>();
                    ref.put("id", api.id());
                    ref.put("name", api.name());
                    ref.put("path", api.path());
                    refs.add(ref);
                }
            }
            if (!refs.isEmpty()) {
                RuleException error = RuleException.conflict("数据源已被接口引用，不能直接删除");
                error.details.put("references", refs);
                throw error;
            }
            catalog.sources.removeIf(source -> source.id().equals(id));
            files.save(catalog);
            audit.add("datasource.delete id=" + id);
        }
    }

    public Map<String, Object> compatibility(int major) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("major", major);
        body.put("compatible", versions.compatible(major));
        body.put("reason", versions.explain(major));
        body.put("testedMajors", versions.testedMajors());
        return body;
    }

    public String passwordOf(Catalog.Source source) { return secrets.decrypt(source.passwordCipher()); }

    public Catalog.Source requireSource(String id) {
        synchronized (catalog) { return require(id); }
    }

    private Map<String, Object> persist(String id, Draft ready) {
        validate(ready);
        String fingerprint = fingerprint(ready);
        synchronized (catalog) {
            Catalog.Proof proof = catalog.proofs.get(fingerprint);
            if (proof == null) {
                RuleException error = RuleException.conflict("连接信息已变更或尚未测试成功，未重新测试成功之前不能当作已连接");
                error.details.put("echo", echo(ready));
                throw error;
            }
            String storedId = id == null ? Catalog.newId() : id;
            Catalog.Source source = new Catalog.Source(storedId, ready.name(), ready.dbType(), ready.host(), ready.port(), ready.database(), ready.schema(), ready.username(), secrets.encrypt(ready.password()), ready.options(), true, fingerprint, proof.version(), proof.major());
            replace(source);
            files.save(catalog);
            audit.add("datasource.save id=" + storedId + " connected=true");
            return view(source);
        }
    }

    private void replace(Catalog.Source source) {
        catalog.sources.removeIf(item -> item.id().equals(source.id()));
        catalog.sources.add(source);
    }

    private Catalog.Source require(String id) {
        return catalog.sources.stream().filter(source -> source.id().equals(id)).findFirst().orElseThrow(() -> RuleException.bad("数据源不存在"));
    }

    private String resolvePassword(String existingId, Draft draft, boolean passwordProvided) {
        if (passwordProvided) {
            if (draft.password() == null || draft.password().isEmpty()) throw RuleException.bad("密码不能为空");
            return draft.password();
        }
        if (existingId == null) throw RuleException.bad("密码不能为空");
        synchronized (catalog) { return secrets.decrypt(require(existingId).passwordCipher()); }
    }

    private Draft normalized(Draft draft, String password) {
        String type = draft.dbType() == null ? "" : draft.dbType().trim();
        if (type.equalsIgnoreCase("postgresql") || type.equalsIgnoreCase("postgres")) type = "PostgreSQL";
        String schema = draft.schema() == null || draft.schema().isBlank() ? "public" : draft.schema().trim();
        Map<String, String> options = normalizeOptions(draft.options());
        return new Draft(draft.name() == null ? "" : draft.name().trim(), type, draft.host() == null ? "" : draft.host().trim(), draft.port(), draft.database() == null ? "" : draft.database().trim(), schema, draft.username() == null ? "" : draft.username().trim(), password, options);
    }

    private Map<String, String> normalizeOptions(Map<String, String> options) {
        Map<String, String> clean = new TreeMap<>();
        if (options == null) return clean;
        for (var entry : options.entrySet()) {
            if (!OPTION_KEYS.contains(entry.getKey())) throw RuleException.bad("不支持的连接选项：" + entry.getKey());
            if ("password".equalsIgnoreCase(entry.getKey())) throw RuleException.bad("密码请放在密码字段");
            String value = entry.getValue() == null ? "" : entry.getValue();
            switch (entry.getKey()) {
                case "sslmode" -> { if (!SSL_MODES.contains(value)) throw RuleException.bad("sslmode 不合法"); }
                case "connectTimeout", "socketTimeout" -> {
                    if (!value.matches("[1-9][0-9]{0,2}")) throw RuleException.bad(entry.getKey() + " 不合法");
                }
                case "ApplicationName" -> { if (!value.matches("[A-Za-z0-9_.\\-]{1,64}")) throw RuleException.bad("ApplicationName 不合法"); }
                case "tcpKeepAlive" -> { if (!value.equals("true") && !value.equals("false")) throw RuleException.bad("tcpKeepAlive 不合法"); }
                default -> throw RuleException.bad("不支持的连接选项");
            }
            clean.put(entry.getKey(), value);
        }
        return clean;
    }

    private void validate(Draft draft) {
        if (draft.name().isBlank()) throw RuleException.bad("名称不能为空");
        if (!"PostgreSQL".equals(draft.dbType())) throw RuleException.bad("本期只支持 PostgreSQL");
        PgConnections.requireSafe(draft.host(), draft.port(), draft.database(), draft.schema(), draft.username());
        if (draft.password() == null || draft.password().isEmpty()) throw RuleException.bad("密码不能为空");
    }

    private boolean sameConnection(Catalog.Source existing, Draft draft) {
        return existing.dbType().equals(draft.dbType()) && existing.host().equals(draft.host()) && existing.port() == draft.port()
                && existing.database().equals(draft.database()) && existing.schema().equals(draft.schema())
                && existing.username().equals(draft.username()) && existing.options().equals(draft.options())
                && secrets.decrypt(existing.passwordCipher()).equals(draft.password());
    }

    public String fingerprint(Draft draft) {
        try {
            String raw = mapper.writeValueAsString(List.of(draft.dbType(), draft.host(), draft.port(), draft.database(), draft.schema(), draft.username(), draft.password(), new TreeMap<>(draft.options())));
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) hex.append(String.format(Locale.ROOT, "%02x", b));
            return hex.toString();
        } catch (Exception e) {
            throw RuleException.bad("连接信息无法核对");
        }
    }

    private Map<String, Object> echo(Draft draft) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", draft.name());
        body.put("dbType", draft.dbType());
        body.put("host", draft.host());
        body.put("port", draft.port());
        body.put("database", draft.database());
        body.put("schema", draft.schema());
        body.put("username", draft.username());
        body.put("options", draft.options());
        body.put("passwordSet", draft.password() != null && !draft.password().isEmpty());
        return body;
    }

    private Map<String, Object> view(Catalog.Source source) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", source.id());
        body.put("name", source.name());
        body.put("dbType", source.dbType());
        body.put("host", source.host());
        body.put("port", source.port());
        body.put("database", source.database());
        body.put("schema", source.schema());
        body.put("username", source.username());
        body.put("options", source.options());
        body.put("passwordSet", true);
        body.put("connected", source.connected());
        body.put("testedVersion", source.testedVersion());
        body.put("testedMajor", source.testedMajor());
        return body;
    }
}
