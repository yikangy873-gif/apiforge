package com.lingye.server.admin;

import com.lingye.server.contract.Platform;
import com.lingye.server.RuleException;
import com.lingye.server.metadata.MetadataService;
import com.lingye.server.metadata.SqlTableReferences;
import jakarta.annotation.PreDestroy;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Read-only auxiliary metadata; errors never enter the existing SQL execution path. */
@RestController
public final class MetadataController {
    private final MetadataService metadata;
    public MetadataController(Platform platform) { metadata = new MetadataService(platform); }

    @GetMapping("/api/datasources/{id}/tables")
    public MetadataService.TablePage tables(@PathVariable String id,
            @RequestParam(defaultValue = "") String schema, @RequestParam(defaultValue = "") String search,
            @RequestParam(defaultValue = "50") int limit, @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "false") boolean refresh) {
        return metadata.listTables(id, schema, search, limit, offset, refresh);
    }

    @GetMapping("/api/datasources/{id}/table-structure")
    public MetadataService.TableStructure tableStructure(@PathVariable String id,
            @RequestParam(defaultValue = "") String schema, @RequestParam String name,
            @RequestParam(defaultValue = "false") boolean refresh) {
        return metadata.tableStructure(id, schema, name, refresh);
    }

    @PostMapping("/api/sql/tables")
    public SqlTableReferences.Analysis sqlTables(@RequestBody JsonNode body) {
        if (!body.path("sql").isString()) throw RuleException.bad("sql 必须是字符串", "sql");
        return SqlTableReferences.analyze(body.path("sql").asString());
    }

    @PreDestroy public void close() { metadata.close(); }
}
