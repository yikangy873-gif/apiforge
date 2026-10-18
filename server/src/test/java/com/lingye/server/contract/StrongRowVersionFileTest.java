package com.lingye.server.contract;

import com.lingye.server.RuleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class StrongRowVersionFileTest {
    final ObjectMapper json=new ObjectMapper();
    final PublishOnlySnapshotTest fixture=new PublishOnlySnapshotTest();
    @TempDir Path dir;
    @Test void legacyFileBackfillsAppAndSourceVersionsAndPersistsIndependentSourceEdits() throws Exception {
        String app,source;
        try(var p=fixture.filePlatform(dir)) {app=fixture.app(p,"legacy");source=fixture.source(p);}
        Path file=dir.resolve("contract-catalog.json");ObjectNode root=(ObjectNode)json.readTree(Files.readString(file));
        ((ObjectNode)root.path("apps").get(0)).remove("rowVersion");
        ((ObjectNode)root.path("sources").get(0)).remove("rowVersion");((ObjectNode)root.path("sources").get(0)).put("configVersion",4);
        Files.writeString(file,json.writeValueAsString(root));
        try(var p=fixture.filePlatform(dir)) {
            assertEquals(1L,p.getApp(app).get("rowVersion"));assertEquals(4L,p.getSource(source).get("rowVersion"));
            ObjectNode body=json.valueToTree(p.getSource(source));body.put("name","renamed");assertEquals(5L,p.updateSource(source,body).get("rowVersion"));
        }
        try(var p=fixture.filePlatform(dir)) {assertEquals(5L,p.getSource(source).get("rowVersion"));}
        assertEquals(4,json.readTree(Files.readString(file)).path("sources").get(0).path("configVersion").asLong());
    }
    @Test void legacyCatalogMigrationBackfillsVersionsAndStillPassesRoundTripValidation() throws Exception {
        String app,source,endpoint;
        try(var p=fixture.filePlatform(dir.resolve("catalog"))) {
            app=fixture.app(p,"migrate");source=fixture.source(p);
            endpoint=(String)p.createEndpoint(app,fixture.endpoint("n","/n",source,"SELECT 1 AS n")).get("id");
        }
        Path file=dir.resolve("catalog/contract-catalog.json");ObjectNode root=(ObjectNode)json.readTree(Files.readString(file));
        for(String field:List.of("apps","sources","endpoints")) for(var entity:root.path(field)) ((ObjectNode)entity).remove("rowVersion");
        ((ObjectNode)root.path("sources").get(0)).put("configVersion",4);Files.writeString(file,json.writeValueAsString(root));
        try(var pg=new com.lingye.server.support.IsolatedPostgres(dir.resolve("database"))) {
            String url="jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres";
            assertTrue(new com.lingye.server.migrate.CatalogMigrator().run(dir.resolve("catalog"),url,"lingye","fixture-password",false).ok);
            try(var p=Platform.openPostgres(dir.resolve("catalog"),url,"lingye","fixture-password")) {
                assertEquals(1L,p.getApp(app).get("rowVersion"));assertEquals(4L,p.getSource(source).get("rowVersion"));assertEquals(1L,p.getEndpoint(app,endpoint).get("rowVersion"));
            }
        }
    }
    @Test void fileWriteFailureRestoresVersionsAndDraftsForUpdatesRollbackAndInvalidation() throws Exception {
        try(var p=fixture.filePlatform(dir)) {
            String app=fixture.app(p,"failures"), source=fixture.source(p);
            String endpoint=(String)p.createEndpoint(app,fixture.endpoint("n","/n",source,"SELECT 1 AS n")).get("id");
            p.testEndpoint(app,endpoint,json.createObjectNode());p.publish(app,endpoint);
            Map<String,Object> appBefore=p.getApp(app),sourceBefore=p.getSource(source),endpointBefore=p.getEndpoint(app,endpoint);
            String revision=(String)endpointBefore.get("revisionId");
            Path file=dir.resolve("contract-catalog.json"),backup=dir.resolve("catalog-backup.json");Files.move(file,backup);Files.createDirectory(file);
            try {
                assertThrows(RuntimeException.class,()->p.updateApp(app,((ObjectNode)json.valueToTree(appBefore)).put("name","changed")));
                assertEquals(appBefore,p.getApp(app));
                assertThrows(RuntimeException.class,()->p.updateSource(source,((ObjectNode)json.valueToTree(sourceBefore)).put("host","other")));
                assertEquals(sourceBefore,p.getSource(source));assertEquals(endpointBefore,p.getEndpoint(app,endpoint));
                assertThrows(RuntimeException.class,()->p.updateEndpoint(app,endpoint,((ObjectNode)json.valueToTree(endpointBefore)).put("sql","SELECT 2 AS n")));
                assertEquals(endpointBefore,p.getEndpoint(app,endpoint));
                assertThrows(RuntimeException.class,()->p.rollback(app,endpoint,json.createObjectNode().put("revisionId",revision).put("rowVersion",1)));
                assertEquals(endpointBefore,p.getEndpoint(app,endpoint));
                assertThrows(RuntimeException.class,()->p.invalidate(source));assertEquals(sourceBefore,p.getSource(source));
                assertThrows(RuntimeException.class,()->p.invalidateActive(source));assertEquals(sourceBefore,p.getSource(source));assertEquals(endpointBefore,p.getEndpoint(app,endpoint));
            } finally {Files.delete(file);Files.move(backup,file);}
        }
    }
}
