import com.lingye.server.contract.Platform;
import com.lingye.server.engine.ParamBinder;
import com.lingye.server.transform.GroovyResponseTransform;
import com.sharedagent.capability.AgentRegistry;
import com.sharedagent.sql.SqlProposalValidator;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Synthetic acceptance only. The shell owns the fresh PostgreSQL cluster and its cleanup. */
public final class SqlQueryPlanAcceptance {
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
        .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final String RESPONSE_EXAMPLE = """
        {"code":200,"success":true,"data":{"resultCode":"0","resultMessage":"处理成功",
         "info":[{"staffName":"示例员工","staffCode":"SAMPLE_ONLY","staffId":230247}]},"msg":"操作成功"}
        """;
    private static final List<Employee> EMPLOYEES = List.of(
        new Employee("1", "张三", "STAFF_SINGLE", "000001"),
        new Employee("9007199254740993", "王'小明\\分部", "CN'\\员工", "000002"),
        new Employee("3", null, "NULL_NAME", "000002"),
        new Employee("4", "李四", "SAME_PHONE_OTHER_STAFF", "000002"),
        new Employee("5", "注入字面量员工", "INJECTION_LITERAL", "' OR 1=1 --"));
    private record Employee(String id, String name, String code, String phone) {}

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--allocate-port".equals(args[0])) {
            try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                System.out.println(socket.getLocalPort());
            }
            return;
        }
        check(args.length == 3 || args.length == 4,
            "Usage: SqlQueryPlanAcceptance <port> <owned-pg-data> <evidence-directory> [external-output.json]");
        int port = Integer.parseInt(args[0]);
        check(port >= 1024 && port <= 65535, "Expected a temporary unprivileged port");
        Path ownedData = Path.of(args[1]).toRealPath();
        Path evidence = Path.of(args[2]).toRealPath();
        check(ownedData.getParent().equals(evidence) && ownedData.getFileName().toString().equals("pg"),
            "PostgreSQL must belong to this acceptance evidence directory");
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/postgres?connectTimeout=5&socketTimeout=10";
        try (Connection db = DriverManager.getConnection(url, "lingye_plan_acceptance", "")) {
            // Refuse all DDL unless the server is the exact fresh cluster created by our shell.
            try (var query = db.createStatement(); var result = query.executeQuery("SHOW data_directory")) {
                check(result.next() && Path.of(result.getString(1)).toRealPath().equals(ownedData),
                    "Refusing to use a PostgreSQL cluster not owned by this acceptance run");
            }
            createFixture(db);
            ObjectNode context = context(db);
            JsonNode plan = JSON.readTree("""
                {"status":"planned","questions":[],"table":"ids_busi.bfm_staff",
                 "fields":[{"column":"staff_name","outputField":"staffName"},
                           {"column":"staff_code","outputField":"staffCode"},
                           {"column":"staff_id","outputField":"staffId"}],
                 "filters":[{"column":"phone","requestPath":"phone"}]}
                """);
            var capability = new AgentRegistry().get("sql-interface");
            capability.validateContext(context);
            JsonNode compiled = capability.decodeModelOutput(context, plan);
            check("proposed".equals(compiled.path("status").asString()), "Fixed supported plan must compile to a proposal");
            check(new SqlProposalValidator().validate(context, compiled).isEmpty(), "Compiled public proposal failed static validation");
            JsonNode output = compiled;
            if (args.length == 4) {
                Path external = Path.of(args[3]).toRealPath();
                check(Files.size(external) <= 65_536, "External public result exceeds 64 KiB");
                output = JSON.readTree(Files.readString(external));
                check("proposed".equals(output.path("status").asString()), "External result must contain a proposed public proposal");
                check(new SqlProposalValidator().validate(context, output).isEmpty(), "External public proposal failed static validation");
                for (String field : List.of("sql", "parameters", "responseContract", "outputFields", "usedTables"))
                    check(compiled.path("proposal").path(field).equals(output.path("proposal").path(field)),
                        "External executable configuration differs from fixed compilation: " + field);
                Files.writeString(evidence.resolve("external-source.txt"), external + System.lineSeparator());
                System.out.println("PASS external executable configuration matches fixed compilation; executing imported proposal");
            }
            JsonNode proposal = output.path("proposal");
            validateContract(proposal);
            JsonNode descriptor = JSON.readTree(proposal.path("responseContract").path("envelope").path("json").asString());
            check("groovy-response.v1".equals(descriptor.path("version").asString()), "Unexpected response descriptor version");
            String script = descriptor.path("script").asString();
            GroovyResponseTransform.validate(script, Set.of("staffName", "staffCode", "staffId"));
            Files.writeString(evidence.resolve("context.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(context));
            Files.writeString(evidence.resolve("plan.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(plan));
            Files.writeString(evidence.resolve("compiled-proposal.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(compiled));
            Files.writeString(evidence.resolve("proposal.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(output));
            ArrayNode cases = JSON.createArrayNode();
            verifyCase(db, proposal, script, "zero-matches", "not-present", 0, cases);
            verifyCase(db, proposal, script, "one-match-and-leading-zero-phone", "000001", 1, cases);
            verifyCase(db, proposal, script, "multiple-same-phone-chinese-quotes-backslash-null-bigint", "000002", 3, cases);
            verifyCase(db, proposal, script, "injection-does-not-expand-query", "000001' OR '1'='1", 0, cases);
            verifyCase(db, proposal, script, "injection-shaped-value-matches-only-itself", "' OR 1=1 --", 1, cases);
            Files.writeString(evidence.resolve("results.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(cases));
            System.out.println("PASS: 5 isolated PostgreSQL scenarios; model calls=0; business databases=0; save/publish calls=0");
            System.out.println("Compared complete response JSON; info order is normalized only for comparison because the query has no ORDER BY.");
        }
    }

    private static void createFixture(Connection db) throws Exception {
        try (var sql = db.createStatement()) {
            sql.execute("CREATE SCHEMA ids_busi");
            sql.execute("CREATE TABLE ids_busi.bfm_staff (staff_id numeric(20,0) PRIMARY KEY, staff_name text NULL, staff_code text NOT NULL, phone text NOT NULL)");
        }
        try (var insert = db.prepareStatement("INSERT INTO ids_busi.bfm_staff(staff_id,staff_name,staff_code,phone) VALUES (?,?,?,?)")) {
            for (Employee row : EMPLOYEES) {
                insert.setBigDecimal(1, new java.math.BigDecimal(row.id()));
                insert.setString(2, row.name()); insert.setString(3, row.code()); insert.setString(4, row.phone());
                check(insert.executeUpdate() == 1, "Synthetic row insertion failed");
            }
        }
    }

    private static ObjectNode context(Connection db) throws Exception {
        ObjectNode context = JSON.createObjectNode().put("generationMode", "query-plan.v1")
            .put("dialect", "postgresql").put("requestMethod", "POST").put("requestPathStyle", "dotted")
            .put("supportsGroovyResponse", true).put("currentSql", "");
        context.putArray("requestParameterTypes").add("string").add("integer").add("number").add("boolean");
        ObjectNode requirements = context.putObject("requirements").put("businessLogic", "按手机号精确查询员工，返回全部匹配员工");
        requirements.putArray("inputs").add("phone 字符串，必填非空，精确匹配");
        requirements.putArray("outputs").add("staffName、staffCode、staffId，全部匹配行放入 data.info");
        context.putArray("relations"); context.putObject("runtimeContract");
        context.putObject("examples").put("requestJson", "{\"phone\":\"000001\"}").put("responseJson", RESPONSE_EXAMPLE);
        ObjectNode table = context.putArray("tables").addObject().put("schema", "ids_busi").put("name", "bfm_staff");
        ArrayNode columns = table.putArray("columns"); table.putArray("foreignKeys");
        try (var sql = db.createStatement(); var rows = sql.executeQuery("""
            SELECT a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod) AS type, NOT a.attnotnull AS nullable,
                   EXISTS (SELECT 1 FROM pg_catalog.pg_constraint c
                           WHERE c.conrelid=a.attrelid AND c.contype='p' AND a.attnum=ANY(c.conkey)) AS primary_key
            FROM pg_catalog.pg_attribute a
            WHERE a.attrelid='ids_busi.bfm_staff'::regclass AND a.attnum>0 AND NOT a.attisdropped
            ORDER BY a.attnum
            """)) {
            while (rows.next()) columns.addObject().put("name", rows.getString("attname")).put("type", rows.getString("type"))
                .put("nullable", rows.getBoolean("nullable")).put("primaryKey", rows.getBoolean("primary_key"))
                .put("unique", rows.getBoolean("primary_key"));
        }
        check(columns.size() == 4 && "numeric(20,0)".equals(columns.get(0).path("type").asString()), "Fixture metadata differs from the target case");
        return context;
    }

    private static void validateContract(JsonNode proposal) {
        JsonNode parameters = proposal.path("parameters");
        check(parameters.isArray() && parameters.size() == 1, "Acceptance supports exactly one named parameter");
        JsonNode p = parameters.get(0);
        check(p.propertyNames().equals(Set.of("name", "valueType", "required", "nullable", "requestPath", "itemType", "defaultValue")), "Unexpected parameter fields");
        for (String field : List.of("name", "valueType", "requestPath")) check(p.path(field).isString(), "Parameter " + field + " must be a string");
        check("phone".equals(p.path("name").asString()) && "phone".equals(p.path("requestPath").asString())
            && "string".equals(p.path("valueType").asString()), "phone must preserve its original request path and string type");
        check(p.path("required").isBoolean() && p.path("required").asBoolean(), "phone must be required");
        check(p.path("nullable").isBoolean() && !p.path("nullable").asBoolean(), "phone must be non-nullable");
        check(p.path("itemType").isNull() && p.path("defaultValue").isNull(), "Scalar phone must not acquire item/default values");
        JsonNode example = JSON.readTree(proposal.path("requestExample").path("json").asString());
        check(example.isObject() && example.propertyNames().equals(Set.of("phone")) && example.path("phone").isString(),
            "Request example must preserve the phone path and string transport type");
        check(proposal.path("outputFields").equals(JSON.readTree("[\"staffName\",\"staffCode\",\"staffId\"]")), "Output alias order changed");
        check(proposal.path("responseContract").path("fields").equals(JSON.readTree("""
            [{"name":"staffName","valueType":"string"},{"name":"staffCode","valueType":"string"},{"name":"staffId","valueType":"integer"}]
            """)), "Output field types must be derived from real metadata");
        check("array".equals(proposal.path("responseContract").path("shape").asString()), "Groovy input must remain rows");
    }

    private static void verifyCase(Connection db, JsonNode proposal, String script, String label, String phone,
                                   int count, ArrayNode evidence) throws Exception {
        JsonNode p = proposal.path("parameters").get(0);
        Platform.Param parameter = new Platform.Param("phone", p.path("name").asString(), p.path("valueType").asString(),
            p.path("required").asBoolean(), p.path("nullable").asBoolean(), false, null, "", "000001", null, p.path("requestPath").asString());
        ParamBinder.validateDefinition(parameter);
        Map<String, Object> bound = ParamBinder.bind(List.of(parameter), Map.of("phone", phone));
        check(bound.size() == 1 && phone.equals(bound.get("phone")), "Binder changed or widened the input");
        String sql = proposal.path("sql").asString();
        int placeholder = sql.indexOf(":phone");
        check(placeholder >= 0 && placeholder == sql.lastIndexOf(":phone"), "This harness only executes one :phone binding");
        String jdbcSql = sql.substring(0, placeholder) + "?" + sql.substring(placeholder + ":phone".length());
        List<Map<String, Object>> rows = new ArrayList<>();
        try (var query = db.prepareStatement(jdbcSql)) {
            query.setQueryTimeout(5); query.setObject(1, bound.get("phone"));
            try (ResultSet result = query.executeQuery()) {
                while (result.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int column = 1; column <= result.getMetaData().getColumnCount(); column++)
                        row.put(result.getMetaData().getColumnLabel(column), result.getObject(column));
                    rows.add(row);
                }
            }
        }
        check(rows.size() == count, label + ": SQL row count differs");
        Object transformed = GroovyResponseTransform.evaluate(script, rows);
        // Compare the actual wire JSON, keeping arbitrary precision rather than converting through double.
        JsonNode actual = JSON.readTree(JSON.writeValueAsString(transformed));
        ObjectNode expected = JSON.createObjectNode().put("code", 200).put("success", true).put("msg", "操作成功");
        ArrayNode info = expected.putObject("data").put("resultCode", "0").put("resultMessage", "处理成功").putArray("info");
        for (Employee employee : EMPLOYEES) if (employee.phone().equals(phone))
            info.addObject().put("staffName", employee.name()).put("staffCode", employee.code()).put("staffId", new BigInteger(employee.id()));
        check(normalize(actual).equals(normalize(expected)), label + ": complete response JSON differs\nExpected: " + expected + "\nActual: " + actual);
        for (JsonNode row : actual.path("data").path("info")) check(row.path("staffId").isIntegralNumber(), "staffId must be an exact integral JSON number");
        evidence.addObject().put("case", label).put("rowCount", rows.size()).put("passed", true).set("response", actual);
        System.out.println("PASS " + label + " (rows=" + rows.size() + ")");
    }

    private static JsonNode normalize(JsonNode response) {
        ObjectNode normalized = (ObjectNode) JSON.readTree(JSON.writeValueAsString(response));
        List<JsonNode> rows = new ArrayList<>(); normalized.path("data").path("info").forEach(rows::add);
        rows.sort(Comparator.comparing(row -> row.path("staffId").bigIntegerValue()));
        ArrayNode ordered = JSON.createArrayNode(); rows.forEach(ordered::add);
        ((ObjectNode) normalized.path("data")).set("info", ordered);
        return normalized;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
