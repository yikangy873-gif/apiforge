package com.lingye.server.contract;

import com.lingye.server.datasource.*;
import com.lingye.server.store.PostgresCatalogRepository;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class PlatformPoolOwnershipTest {
    @TempDir Path dir;
    final ObjectMapper json=new ObjectMapper();
    @Test void detachedSavesAndHistoricalTrialsRetireTheOwnersUnusedPools() throws Exception {
        try(var pg=new IsolatedPostgres(dir);var first=platform(pg);var other=platform(pg)) {
            ObjectNode source=json.valueToTree(Map.of("name","db","host","127.0.0.1","port",pg.port,"database","postgres","schema","public","username","lingye","password","fixture-password","options","ApplicationName=history-pool-v1"));
            first.testConnection(source);String ds=(String)first.createSource(source).get("id");
            String app=(String)first.createApp(json.valueToTree(Map.of("name","pools","code","pools"))).get("id");
            String ep=(String)first.createEndpoint(app,json.valueToTree(Map.of("name","query","path","/query","method","GET","datasourceId",ds,"sql","SELECT 1 AS n"))).get("id");
            assertEquals("passed",first.testEndpoint(app,ep,json.createObjectNode()).get("outcome"));
            assertEquals(true,first.publish(app,ep).get("ok"));
            String oldRevision=(String)first.getEndpoint(app,ep).get("publishedRevisionId");
            assertTrue(oldConnections(pg)>0);
            other.offline(app,ep);
            source.put("id",ds).put("options","ApplicationName=history-pool-v2");
            assertEquals(true,other.testConnection(source).get("ok"));
            other.updateSource(ds,source.put("rowVersion", ((Number)other.getSource(ds).get("rowVersion")).longValue()));
            assertEquals("passed",first.testEndpoint(app,ep,json.createObjectNode()).get("outcome"));
            assertOldPoolClosed(pg,"Detached test save must retire the actual owner's stale pool");
            assertEquals(true,first.publish(app,ep).get("ok"));
            assertEquals("passed",first.testRevision(app,ep,oldRevision,json.createObjectNode()).get("outcome"));
            assertOldPoolClosed(pg,"Historical revision's temporary pool must close on return");
        }
    }
    private Platform platform(IsolatedPostgres pg) {
        return new Platform(dir.resolve("catalog"),new PgConnectionTester(),new VersionRegistry(dir.resolve("versions.json")),null,
                new PostgresCatalogRepository("jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres","lingye","fixture-password"));
    }
    private int oldConnections(IsolatedPostgres pg)throws Exception {
        try(var c=pg.connection();var s=c.createStatement();var r=s.executeQuery("SELECT count(*) FROM pg_stat_activity WHERE application_name='history-pool-v1'")){r.next();return r.getInt(1);}
    }
    private void assertOldPoolClosed(IsolatedPostgres pg,String message)throws Exception {
        long end=System.nanoTime()+2_000_000_000L;int count;
        do {count=oldConnections(pg);if(count>0)Thread.sleep(10);}while(count>0&&System.nanoTime()<end);
        assertEquals(0,count,message);
    }
}
