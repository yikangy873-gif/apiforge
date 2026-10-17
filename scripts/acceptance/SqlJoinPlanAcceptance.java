import com.lingye.server.contract.Platform;
import com.lingye.server.RuleException;
import com.lingye.server.engine.ParamBinder;
import com.lingye.server.transform.GroovyResponseTransform;
import com.sharedagent.sql.SqlProposalValidator;
import com.sharedagent.sql.SqlQueryPlan;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.select.PlainSelect;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Synthetic acceptance only. The shell owns the fresh PostgreSQL cluster and cleanup. */
public final class SqlJoinPlanAcceptance {
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
        .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final List<String> OUTPUTS = List.of("staffName", "staffCode", "orgName", "staffId", "orgId");
    private static final Set<String> TABLES = Set.of("ids_busi.bfm_staff", "ids_busi.bfm_staff_org", "ids_busi.bfm_org");
    private static final String RESPONSE_EXAMPLE = """
        {"code":200,"success":true,"data":{"resultCode":"0","resultMessage":"处理成功",
         "info":[{"staffName":"示例员工","staffCode":"SAMPLE_ONLY","orgName":"示例机构","staffId":230247,"orgId":100001}]},"msg":"操作成功"}
        """;
    private static final String PLAN = """
        {"status":"planned","questions":[],"table":"ids_busi.bfm_staff",
         "joins":[{"left":"ids_busi.bfm_staff.staff_id","right":"ids_busi.bfm_staff_org.staff_id"},
                  {"left":"ids_busi.bfm_staff_org.org_id","right":"ids_busi.bfm_org.org_id"}],
         "fields":[{"source":"ids_busi.bfm_staff.staff_name","outputField":"staffName"},
                   {"source":"ids_busi.bfm_staff.staff_code","outputField":"staffCode"},
                   {"source":"ids_busi.bfm_org.org_name","outputField":"orgName"},
                   {"source":"ids_busi.bfm_staff.staff_id","outputField":"staffId"},
                   {"source":"ids_busi.bfm_org.org_id","outputField":"orgId"}],
         "filters":[{"source":"ids_busi.bfm_staff.phone","requestPath":"phone"}]}
        """;
    private record Employee(String id, String name, String code, String phone) {}
    private record Organization(String id, String name) {}
    private record Membership(String staffId, String orgId) {}
    private static final List<Employee> EMPLOYEES = List.of(
        new Employee("1", "张三", "SINGLE", "000001"),
        new Employee("2", "无关联员工", "NO_RELATION", "000002"),
        new Employee("3", "孤立机构员工", "DANGLING_ORG", "000003"),
        new Employee("4", "同号员工甲", "SAME_PHONE_A", "000004"),
        new Employee("5", "同号员工乙", "SAME_PHONE_B", "000004"),
        new Employee("6", "多机构员工", "MULTI_ORG", "000005"),
        new Employee("7", "重复关系员工", "DUPLICATE_RELATION", "000006"),
        new Employee("9007199254740993", "王'小明\\分部", "CN'\\员工", "000007"),
        new Employee("9", null, "NULL_NAMES", "000007"),
        new Employee("10", "注入字面量员工", "INJECTION_LITERAL", "' OR 1=1 --"),
        new Employee("11", "混合有效关系员工", "MIXED_RELATIONS", "000008"),
        new Employee("12", "同号无关联员工", "SAME_PHONE_NO_RELATION", "000004"),
        new Employee("9007199254740997", "单'人\\大整数", "FLAT'\\员工", "000009"),
        new Employee("15", null, "FLAT_NULL_NAMES", "000010"));
    private static final List<Organization> ORGANIZATIONS = List.of(
        new Organization("101", "总部"), new Organization("104", "甲机构"),
        new Organization("105", "乙机构"), new Organization("106", "第二机构"),
        new Organization("9007199254740995", "研'发\\机构"), new Organization("109", null),
        new Organization("110", "注入字面量所属机构"));
    private static final List<Membership> MEMBERSHIPS = List.of(
        new Membership("1", "101"), new Membership("3", "999"),
        new Membership("4", "104"), new Membership("5", "105"),
        new Membership("6", "101"), new Membership("6", "106"),
        new Membership("7", "101"), new Membership("7", "101"),
        new Membership("9007199254740993", "9007199254740995"), new Membership("9", "109"),
        new Membership("10", "110"), new Membership("11", "101"), new Membership("11", "999"),
        new Membership("999", "101"), new Membership("9007199254740997", "9007199254740995"),
        new Membership("15", "109"));

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--allocate-port".equals(args[0])) {
            try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                System.out.println(socket.getLocalPort());
            }
            return;
        }
        check(args.length == 3 || args.length == 4,
            "Usage: SqlJoinPlanAcceptance <port> <owned-pg-data> <evidence-directory> [external-output.json]");
        int port = Integer.parseInt(args[0]);
        check(port >= 1024 && port <= 65535, "Expected a temporary unprivileged port");
        Path ownedData = Path.of(args[1]).toRealPath();
        Path evidence = Path.of(args[2]).toRealPath();
        check(ownedData.getParent().equals(evidence) && ownedData.getFileName().toString().equals("pg"),
            "PostgreSQL must belong to this acceptance evidence directory");
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/postgres?connectTimeout=5&socketTimeout=10";
        try (Connection db = DriverManager.getConnection(url, "lingye_join_acceptance", "")) {
            // No DDL is allowed until the server proves it is our newly created isolated cluster.
            try (var query = db.createStatement(); var result = query.executeQuery("SHOW data_directory")) {
                check(result.next() && Path.of(result.getString(1)).toRealPath().equals(ownedData),
                    "Refusing to use a PostgreSQL cluster not owned by this acceptance run");
            }
            createFixture(db);
            ObjectNode context = context(db);
            ObjectNode flatContext = (ObjectNode) context.deepCopy();
            flatContext.put("supportsSingleObjectResponse", true);
            ((ObjectNode) flatContext.path("examples")).put("responseJson",
                JSON.readTree(RESPONSE_EXAMPLE).path("data").path("info").get(0).toString());
            JsonNode plan = JSON.readTree(PLAN);
            new SqlProposalValidator().validateContext(context);
            JsonNode compiled = SqlQueryPlan.compile(context, plan);
            validatePublicResult(context, compiled, "Compiled");
            JsonNode flatCompiled = SqlQueryPlan.compile(flatContext, plan);
            validatePublicResult(flatContext, flatCompiled, "Flat compiled");
            JsonNode output = compiled;
            JsonNode flatOutput = flatCompiled;
            JsonNode imported = null;
            if (args.length == 4) {
                Path external = Path.of(args[3]).toRealPath();
                check(Files.size(external) <= 65_536, "External public result exceeds 64 KiB");
                imported = JSON.readTree(Files.readString(external));
                validatePublicResult(flatContext, imported, "External");
                // Public contract and real execution establish equivalence; SQL aliases need not be identical.
                for (String field : List.of("parameters", "outputFields"))
                    check(compiled.path("proposal").path(field).equals(imported.path("proposal").path(field)),
                        "External executable contract differs from fixed compilation: " + field);
                check(compiled.path("proposal").path("responseContract").path("fields")
                    .equals(imported.path("proposal").path("responseContract").path("fields")), "External response field types differ");
                boolean flat = externalUsesFlatResponse(imported.path("proposal"));
                validatePublicResult(flat ? flatContext : context, imported, "External matching response shape");
                if (flat) flatOutput = imported; else output = imported;
                Files.writeString(evidence.resolve("external-source.txt"), external + System.lineSeparator());
                Files.writeString(evidence.resolve("external-mode.txt"), flat ? "flat-object\n" : "nested-info-array\n");
                System.out.println("PASS external public result and executable contract; executing imported SQL and response script ("
                    + (flat ? "flat-object" : "nested-info-array") + ")");
            }
            JsonNode proposal = output.path("proposal");
            String script = responseScript(proposal);
            JsonNode flatProposal = flatOutput.path("proposal");
            String flatScript = responseScript(flatProposal);
            writeJson(evidence, "context.json", context); writeJson(evidence, "plan.json", plan);
            writeJson(evidence, "flat-context.json", flatContext);
            writeJson(evidence, "compiled-proposal.json", compiled); writeJson(evidence, "nested-proposal.json", output);
            writeJson(evidence, "flat-compiled-proposal.json", flatCompiled); writeJson(evidence, "flat-proposal.json", flatOutput);
            writeJson(evidence, "proposal.json", imported == null ? output : imported);
            ArrayNode cases = JSON.createArrayNode();
            verifyCase(db, proposal, script, "zero-matches", "not-present", 0, cases);
            verifyCase(db, proposal, script, "one-match-leading-zero-phone", "000001", 1, cases);
            verifyCase(db, proposal, script, "staff-without-membership-is-excluded", "000002", 0, cases);
            verifyCase(db, proposal, script, "dangling-organization-is-excluded", "000003", 0, cases);
            verifyCase(db, proposal, script, "same-phone-different-staff-preserved", "000004", 2, cases);
            verifyCase(db, proposal, script, "multiple-organizations-preserved", "000005", 2, cases);
            verifyCase(db, proposal, script, "duplicate-memberships-not-deduplicated", "000006", 2, cases);
            verifyCase(db, proposal, script, "chinese-quotes-backslash-null-and-exact-bigints", "000007", 2, cases);
            verifyCase(db, proposal, script, "mixed-valid-and-dangling-memberships", "000008", 1, cases);
            verifyCase(db, proposal, script, "injection-does-not-expand-query", "000001' OR '1'='1", 0, cases);
            verifyCase(db, proposal, script, "injection-shaped-value-matches-only-itself", "' OR 1=1 --", 1, cases);
            writeJson(evidence, "results.json", cases);
            ArrayNode flatCases = JSON.createArrayNode();
            verifyFlatCase(db, flatProposal, flatScript, "flat-zero-matches-returns-null", "not-present", 0, flatCases);
            verifyFlatCase(db, flatProposal, flatScript, "flat-one-match-returns-complete-object", "000001", 1, flatCases);
            verifyFlatCase(db, flatProposal, flatScript, "flat-staff-without-membership-returns-null", "000002", 0, flatCases);
            verifyFlatCase(db, flatProposal, flatScript, "flat-dangling-organization-returns-null", "000003", 0, flatCases);
            verifyFlatCase(db, flatProposal, flatScript, "flat-same-phone-multiple-staff-rejected", "000004", 2, flatCases);
            verifyFlatCase(db, flatProposal, flatScript, "flat-multiple-organizations-rejected", "000005", 2, flatCases);
            verifyFlatCase(db, flatProposal, flatScript, "flat-duplicate-memberships-rejected", "000006", 2, flatCases);
            verifyFlatCase(db, flatProposal, flatScript, "flat-multiple-special-value-rows-rejected", "000007", 2, flatCases);
            verifyFlatCase(db, flatProposal, flatScript, "flat-mixed-valid-and-dangling-memberships", "000008", 1, flatCases);
            verifyFlatCase(db, flatProposal, flatScript, "flat-injection-does-not-expand-query", "000001' OR '1'='1", 0, flatCases);
            verifyFlatCase(db, flatProposal, flatScript, "flat-injection-shaped-value-matches-only-itself", "' OR 1=1 --", 1, flatCases);
            verifyFlatCase(db, flatProposal, flatScript, "flat-chinese-quotes-backslash-exact-bigints", "000009", 1, flatCases);
            verifyFlatCase(db, flatProposal, flatScript, "flat-null-text-fields-preserved", "000010", 1, flatCases);
            writeJson(evidence, "flat-results.json", flatCases);
            System.out.println("PASS: 11 isolated PostgreSQL join scenarios; model calls=0; business databases=0; save/publish calls=0");
            System.out.println("PASS: 13 flat-object scenarios; zero=null, one=complete object, multiple rows=rejected without LIMIT or picking first");
            System.out.println("Compared complete response JSON with exact integers and duplicate rows; only info order is normalized.");
        }
    }

    private static void createFixture(Connection db) throws Exception {
        try (var sql = db.createStatement()) {
            sql.execute("CREATE SCHEMA ids_busi");
            sql.execute("CREATE TABLE ids_busi.bfm_staff (staff_id numeric(20,0) PRIMARY KEY, staff_name text NULL, staff_code text NOT NULL, phone text NOT NULL)");
            sql.execute("CREATE TABLE ids_busi.bfm_org (org_id numeric(20,0) PRIMARY KEY, org_name text NULL)");
            // Deliberately no FK or uniqueness: orphan and duplicate relationships are part of the cases.
            sql.execute("CREATE TABLE ids_busi.bfm_staff_org (staff_id numeric(20,0) NOT NULL, org_id numeric(20,0) NOT NULL)");
        }
        try (var insert = db.prepareStatement("INSERT INTO ids_busi.bfm_staff(staff_id,staff_name,staff_code,phone) VALUES (?,?,?,?)")) {
            for (Employee row : EMPLOYEES) {
                insert.setBigDecimal(1, new java.math.BigDecimal(row.id()));
                insert.setString(2, row.name()); insert.setString(3, row.code()); insert.setString(4, row.phone());
                check(insert.executeUpdate() == 1, "Synthetic staff insertion failed");
            }
        }
        try (var insert = db.prepareStatement("INSERT INTO ids_busi.bfm_org(org_id,org_name) VALUES (?,?)")) {
            for (Organization row : ORGANIZATIONS) {
                insert.setBigDecimal(1, new java.math.BigDecimal(row.id())); insert.setString(2, row.name());
                check(insert.executeUpdate() == 1, "Synthetic organization insertion failed");
            }
        }
        try (var insert = db.prepareStatement("INSERT INTO ids_busi.bfm_staff_org(staff_id,org_id) VALUES (?,?)")) {
            for (Membership row : MEMBERSHIPS) {
                insert.setBigDecimal(1, new java.math.BigDecimal(row.staffId()));
                insert.setBigDecimal(2, new java.math.BigDecimal(row.orgId()));
                check(insert.executeUpdate() == 1, "Synthetic membership insertion failed");
            }
        }
    }

    private static ObjectNode context(Connection db) throws Exception {
        ObjectNode context = JSON.createObjectNode().put("generationMode", "query-plan.v1")
            .put("dialect", "postgresql").put("requestMethod", "POST").put("requestPathStyle", "dotted")
            .put("supportsGroovyResponse", true).put("currentSql", "");
        context.putArray("requestParameterTypes").add("string").add("integer").add("number").add("boolean");
        ObjectNode requirements = context.putObject("requirements").put("businessLogic",
            "按 phone 精确查询员工，通过 bfm_staff.staff_id = bfm_staff_org.staff_id、bfm_staff_org.org_id = bfm_org.org_id 关联机构，返回全部匹配关系行，重复关系保留");
        requirements.putArray("inputs").add("phone 字符串，必填非空，精确匹配");
        requirements.putArray("outputs").add("staffName、staffCode、orgName、staffId、orgId，全部匹配行放入 data.info");
        context.putArray("relations"); context.putObject("runtimeContract");
        context.putObject("examples").put("requestJson", "{\"phone\":\"000001\"}").put("responseJson", RESPONSE_EXAMPLE);
        ArrayNode tables = context.putArray("tables");
        for (String name : List.of("bfm_staff", "bfm_staff_org", "bfm_org")) {
            ObjectNode table = tables.addObject().put("schema", "ids_busi").put("name", name);
            ArrayNode columns = table.putArray("columns"); table.putArray("foreignKeys");
            try (var query = db.prepareStatement("""
                SELECT a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod) AS type, NOT a.attnotnull AS nullable,
                       EXISTS (SELECT 1 FROM pg_catalog.pg_constraint c
                               WHERE c.conrelid=a.attrelid AND c.contype='p' AND cardinality(c.conkey)=1 AND a.attnum=ANY(c.conkey)) AS primary_key,
                       EXISTS (SELECT 1 FROM pg_catalog.pg_constraint c
                               WHERE c.conrelid=a.attrelid AND c.contype IN ('p','u') AND cardinality(c.conkey)=1 AND a.attnum=ANY(c.conkey)) AS unique_key
                FROM pg_catalog.pg_attribute a
                WHERE a.attrelid=CAST(? AS regclass) AND a.attnum>0 AND NOT a.attisdropped
                ORDER BY a.attnum
                """)) {
                query.setString(1, "ids_busi." + name);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) columns.addObject().put("name", rows.getString("attname")).put("type", rows.getString("type"))
                        .put("nullable", rows.getBoolean("nullable")).put("primaryKey", rows.getBoolean("primary_key"))
                        .put("unique", rows.getBoolean("unique_key"));
                }
            }
            check(columns.size() == (name.equals("bfm_staff") ? 4 : 2), "Fixture metadata column count changed: " + name);
            for (JsonNode column : columns) if (column.path("name").asString().endsWith("_id"))
                check("numeric(20,0)".equals(column.path("type").asString()), "Fixture ID type must preserve arbitrary precision");
        }
        return context;
    }

    private static void validatePublicResult(JsonNode context, JsonNode output, String label) {
        check("proposed".equals(output.path("status").asString()), label + " plan must be a proposed public result: " + output);
        var diagnostics = new SqlProposalValidator().validate(context, output);
        check(diagnostics.isEmpty(), label + " public proposal failed static validation: " + diagnostics);
        validateContract(output.path("proposal"));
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
            "Request example must preserve the phone path and string transport type; its sample value is not fixed");
        check(proposal.path("outputFields").equals(JSON.valueToTree(OUTPUTS)), "Output alias order changed");
        check(proposal.path("responseContract").path("fields").equals(JSON.readTree("""
            [{"name":"staffName","valueType":"string"},{"name":"staffCode","valueType":"string"},
             {"name":"orgName","valueType":"string"},{"name":"staffId","valueType":"integer"},{"name":"orgId","valueType":"integer"}]
            """)), "Output field types must be derived from real metadata");
        check("array".equals(proposal.path("responseContract").path("shape").asString()), "Groovy input must remain rows");
        Set<String> declared = new LinkedHashSet<>();
        for (JsonNode table : proposal.path("usedTables"))
            check(declared.add(table.path("schema").asString() + "." + table.path("name").asString()), "Duplicate used table");
        check(declared.equals(TABLES), "All three fixture tables must be declared");
        try {
            var parsed = CCJSqlParserUtil.parse(proposal.path("sql").asString());
            check(parsed instanceof PlainSelect, "Join acceptance requires one plain SELECT");
            var select = (PlainSelect) parsed;
            check(select.getJoins() != null && select.getJoins().size() == 2
                && select.getJoins().stream().allMatch(join -> join.isInner() && !join.isLeft() && !join.isRight() && !join.isFull()),
                "Query must use two INNER JOINs");
            check(select.getDistinct() == null && select.getLimit() == null && select.getOffset() == null
                && select.getFetch() == null && select.getGroupBy() == null && select.getHaving() == null
                && (select.getOrderByElements() == null || select.getOrderByElements().isEmpty()),
                "Query must preserve all matching relationship rows without DISTINCT, pagination, grouping or ordering");
        } catch (net.sf.jsqlparser.JSQLParserException invalid) {
            throw new IllegalStateException("Join acceptance SQL could not be parsed", invalid);
        }
    }

    private static void verifyCase(Connection db, JsonNode proposal, String script, String label, String phone,
                                   int count, ArrayNode evidence) throws Exception {
        List<Map<String, Object>> rows = queryRows(db, proposal, phone);
        check(rows.size() == count, label + ": SQL row count differs, expected " + count + ", actual " + rows.size());
        JsonNode actual = JSON.readTree(JSON.writeValueAsString(GroovyResponseTransform.evaluate(script, rows)));
        ObjectNode expected = expected(phone);
        check(expected.path("data").path("info").size() == count, label + ": fixture expectation count differs");
        check(normalize(actual).equals(normalize(expected)), label + ": complete response JSON differs\nExpected: " + expected + "\nActual: " + actual);
        for (JsonNode row : actual.path("data").path("info")) {
            check(row.path("staffId").isIntegralNumber() && row.path("orgId").isIntegralNumber(), "IDs must be exact integral JSON numbers");
            for (String field : List.of("staffName", "staffCode", "orgName"))
                check(row.path(field).isString() || row.path(field).isNull(), "Text field changed type: " + field);
        }
        evidence.addObject().put("case", label).put("rowCount", rows.size()).put("passed", true).set("response", actual);
        System.out.println("PASS " + label + " (rows=" + rows.size() + ")");
    }

    private static void verifyFlatCase(Connection db, JsonNode proposal, String script, String label, String phone,
                                      int count, ArrayNode evidence) throws Exception {
        List<Map<String, Object>> rows = queryRows(db, proposal, phone);
        check(rows.size() == count, label + ": all matching SQL rows must reach the response transform");
        if (count > 1) {
            try {
                GroovyResponseTransform.evaluate(script, rows);
                throw new IllegalStateException(label + ": multiple rows must fail rather than select a first row");
            } catch (RuleException expected) {
                check(expected.getMessage().contains("多") || expected.getMessage().contains("一行"),
                    label + ": expected an actionable cardinality error, got " + expected.getMessage());
                evidence.addObject().put("case", label).put("rowCount", rows.size()).put("passed", true)
                    .put("rejected", true).put("error", expected.getMessage());
            }
        } else {
            JsonNode actual = JSON.readTree(JSON.writeValueAsString(GroovyResponseTransform.evaluate(script, rows)));
            JsonNode expected = count == 0 ? JSON.nullNode() : expected(phone).path("data").path("info").get(0);
            check(actual.equals(JSON.readTree(JSON.writeValueAsString(expected))), label + ": complete flat JSON differs: " + actual);
            evidence.addObject().put("case", label).put("rowCount", rows.size()).put("passed", true).set("response", actual);
        }
        System.out.println("PASS " + label + " (rows=" + rows.size() + (count > 1 ? ", rejected" : "") + ")");
    }

    private static String responseScript(JsonNode proposal) {
        JsonNode descriptor = JSON.readTree(proposal.path("responseContract").path("envelope").path("json").asString());
        check("groovy-response.v1".equals(descriptor.path("version").asString()), "Unexpected response descriptor version");
        String script = descriptor.path("script").asString();
        GroovyResponseTransform.validate(script, Set.copyOf(OUTPUTS));
        return script;
    }

    private static boolean externalUsesFlatResponse(JsonNode proposal) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("staffName", "张三"); row.put("staffCode", "SINGLE"); row.put("orgName", "总部");
        row.put("staffId", BigInteger.ONE); row.put("orgId", new BigInteger("101"));
        JsonNode actual = JSON.readTree(JSON.writeValueAsString(GroovyResponseTransform.evaluate(responseScript(proposal), List.of(row))));
        JsonNode nested = JSON.readTree(JSON.writeValueAsString(expected("000001")));
        if (actual.equals(nested.path("data").path("info").get(0))) return true;
        check(actual.equals(nested), "Imported response must match either the complete nested or flat response contract");
        return false;
    }

    private static List<Map<String, Object>> queryRows(Connection db, JsonNode proposal, String phone) throws Exception {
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
                check(result.getMetaData().getColumnCount() == OUTPUTS.size(), "Unexpected JDBC output count");
                for (int column = 1; column <= OUTPUTS.size(); column++)
                    check(OUTPUTS.get(column - 1).equals(result.getMetaData().getColumnLabel(column)), "Unexpected JDBC output alias");
                while (result.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int column = 1; column <= OUTPUTS.size(); column++)
                        row.put(result.getMetaData().getColumnLabel(column), result.getObject(column));
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    private static ObjectNode expected(String phone) {
        ObjectNode response = JSON.createObjectNode().put("code", 200).put("success", true).put("msg", "操作成功");
        ArrayNode info = response.putObject("data").put("resultCode", "0").put("resultMessage", "处理成功").putArray("info");
        // Independent in-memory relational oracle, including each occurrence of duplicate membership rows.
        for (Employee employee : EMPLOYEES) if (employee.phone().equals(phone))
            for (Membership membership : MEMBERSHIPS) if (membership.staffId().equals(employee.id()))
                for (Organization org : ORGANIZATIONS) if (org.id().equals(membership.orgId()))
                    info.addObject().put("staffName", employee.name()).put("staffCode", employee.code()).put("orgName", org.name())
                        .put("staffId", new BigInteger(employee.id())).put("orgId", new BigInteger(org.id()));
        return response;
    }

    private static JsonNode normalize(JsonNode response) {
        ObjectNode normalized = (ObjectNode) JSON.readTree(JSON.writeValueAsString(response));
        List<JsonNode> rows = new ArrayList<>(); normalized.path("data").path("info").forEach(rows::add);
        rows.sort(Comparator.<JsonNode, BigInteger>comparing(row -> row.path("staffId").bigIntegerValue())
            .thenComparing(row -> row.path("orgId").bigIntegerValue()));
        ArrayNode ordered = JSON.createArrayNode(); rows.forEach(ordered::add);
        ((ObjectNode) normalized.path("data")).set("info", ordered);
        return normalized;
    }

    private static void writeJson(Path directory, String name, JsonNode value) throws Exception {
        Files.writeString(directory.resolve(name), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
