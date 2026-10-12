package com.lingye.server.contract;

import com.lingye.server.sql.SqlTextTest;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class ComplexSqlPgTest {
    final ObjectMapper mapper=new ObjectMapper();
    @Test void verifiedDialectMatrixAndWriteCteGuard(@TempDir Path dir) throws Exception {
        try(var pg=new IsolatedPostgres(dir)) {
            try(var c=pg.connection();var s=c.createStatement()) {
                s.execute("CREATE TABLE items(id bigint PRIMARY KEY, n integer)");
                s.execute("INSERT INTO items VALUES(1,0),(2,0),(3,0)");
                s.execute("CREATE TABLE other(id bigint PRIMARY KEY,n integer)");
                s.execute("INSERT INTO other VALUES(1,0)");
            }
            var p=Platform.open(dir.resolve("app"));
            String app=(String)p.createApp(mapper.valueToTree(Map.of("name","matrix","code","matrix"))).get("id");
            var source=new LinkedHashMap<String,Object>(ProofIsolationTest.source("127.0.0.1"));
            source.put("port",pg.port);source.put("username","lingye");source.put("password","fixture-password");
            p.testConnection(mapper.valueToTree(source));
            String sourceId=(String)p.createSource(mapper.valueToTree(source)).get("id");
            String id=(String)p.createEndpoint(app,mapper.valueToTree(Map.of("name","matrix","path","/matrix","datasourceId",sourceId,"sql","SELECT 1 AS n","maxAffectedRows",1))).get("id");
            var cases=List.of(
                List.of("window","SELECT id, row_number() OVER (ORDER BY id) AS rn FROM items ORDER BY id","[{\"id\":1,\"rn\":1},{\"id\":2,\"rn\":2},{\"id\":3,\"rn\":3}]"),
                List.of("lateral","SELECT i.id, x.doubled FROM items i CROSS JOIN LATERAL (SELECT i.id * 2 AS doubled) x ORDER BY i.id","[{\"id\":1,\"doubled\":2},{\"id\":2,\"doubled\":4},{\"id\":3,\"doubled\":6}]"),
                List.of("distinct-on","SELECT DISTINCT ON (n) n, id FROM items ORDER BY n, id DESC","[{\"n\":0,\"id\":3}]"),
                List.of("union","SELECT 1 AS n UNION ALL SELECT 2 AS n","[{\"n\":1},{\"n\":2}]"),
                List.of("cte","WITH a AS (SELECT 2::int AS n), b AS (SELECT n * 3 AS total FROM a) SELECT total FROM b","[{\"total\":6}]"),
                List.of("write-then-read","INSERT INTO other(id,n) VALUES(2,7); SELECT n FROM other WHERE id=2","[{\"n\":7}]"));
            for(var sample:cases) {
                var request=mapper.valueToTree(Map.of("sql",sample.get(1),"method","POST","params",List.of()));
                assertEquals("valid",p.analyzeSql(request).status(),sample.get(0));
                var result=mapper.valueToTree(p.testEndpoint(app,id,request));
                assertEquals("passed",result.path("outcome").asString(),sample.get(0)+result);
                assertEquals(mapper.readTree(sample.get(2)).toString(),result.path("result").path("rows").toString(),sample.get(0));
            }
            String writeCte="WITH c AS (UPDATE items SET n=10 WHERE id>0 RETURNING id) UPDATE other SET n=20 WHERE id=1 RETURNING id";
            var request=mapper.valueToTree(Map.of("sql",writeCte,"method","POST"));
            assertEquals("invalid",p.analyzeSql(request).status());
            var result=mapper.valueToTree(p.testEndpoint(app,id,request));
            assertEquals("failed",result.path("outcome").asString());
            assertEquals("not_started",result.path("transactionStatus").asString());
            try(var c=pg.connection();var s=c.createStatement();var rows=s.executeQuery("SELECT sum(n) FROM items")){rows.next();assertEquals(0,rows.getInt(1));}
            try(var c=pg.connection();var s=c.createStatement();var rows=s.executeQuery("SELECT sum(n),count(*) FROM other")){rows.next();assertEquals(0,rows.getInt(1));assertEquals(1,rows.getInt(2));}
        }
    }
}
