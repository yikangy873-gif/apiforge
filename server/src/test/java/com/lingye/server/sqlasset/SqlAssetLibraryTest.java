package com.lingye.server.sqlasset;

import com.lingye.server.RuleException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class SqlAssetLibraryTest {
    final ObjectMapper json=new ObjectMapper();
    @Test void revisionsAreImmutableAndScopedToApplication() {
        var assets=json.createArrayNode();
        var body=json.readTree("{\"code\":\"find\",\"name\":\"查询\",\"datasourceId\":\"ds\",\"sql\":\"SELECT 1 AS id\",\"params\":[]}");
        var first=SqlAssetLibrary.create(assets,"app",body);
        var change=(tools.jackson.databind.node.ObjectNode)body.deepCopy();change.put("rowVersion",1);change.put("sql","SELECT 2 AS id");
        var second=SqlAssetLibrary.update(assets,"app",first.path("id").asString(),change);
        assertEquals(2,second.path("latestRevision").asInt());
        assertEquals("SELECT 1 AS id",SqlAssetLibrary.resolve(assets,"app","find",1).path("sql").asString());
        assertEquals("SELECT 2 AS id",SqlAssetLibrary.resolve(assets,"app","find",2).path("sql").asString());
        assertThrows(RuleException.class,()->SqlAssetLibrary.resolve(assets,"other","find",1));
        assertThrows(RuleException.class,()->SqlAssetLibrary.update(assets,"app",first.path("id").asString(),change));
    }
    @Test void duplicateCodeAndUnsafeSqlAreRejected() {
        var assets=json.createArrayNode();var body=json.readTree("{\"code\":\"x\",\"name\":\"x\",\"datasourceId\":\"ds\",\"sql\":\"SELECT 1 AS id\"}");
        SqlAssetLibrary.create(assets,"app",body);
        assertThrows(RuleException.class,()->SqlAssetLibrary.create(assets,"app",body));
        assertThrows(RuleException.class,()->SqlAssetLibrary.create(assets,"app",json.readTree("{\"code\":\"bad\",\"name\":\"bad\",\"datasourceId\":\"ds\",\"sql\":\"DELETE FROM employee\"}")));
        assertThrows(RuleException.class,()->SqlAssetLibrary.create(assets,"app",json.readTree("{\"code\":\"param\",\"name\":\"p\",\"datasourceId\":\"ds\",\"sql\":\"SELECT :id AS id\"}")));
    }
}
