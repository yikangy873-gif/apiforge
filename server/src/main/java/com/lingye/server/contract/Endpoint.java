package com.lingye.server.contract;

import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** 接口的当前草稿配置，以及测试证明、发布状态与发布版本历史。 */
public final class Endpoint {
    ResponseRenderer.Config responseConfig() {
        return new ResponseRenderer.Config(responseShape, responseTemplate, successCode, successMessage, failureCode, failureMessage, responseEncoding, responseScript);
    }
    public ArrayNode selectedTables = new ObjectMapper().createArrayNode();
    public ObjectNode agentContext;
    public ObjectNode testInput;
    public String mode="script"; public JsonNode workflow, responseMapping, frozenWorkflow;
    ObjectNode extensions;
    public final String id; public final String appId; public String name; public String path; public String pathMode = EndpointRoutePolicy.PREFIXED; public int successHttpStatus = 200; public String transport = com.lingye.server.http.EndpointTransport.HTTPS; public String method; public String contentType; public String datasourceId; public String jsonExample; public List<Param> params; public String sql; public int timeoutSec; public int maxReturnRows; public int maxAffectedRows; public String testStatus = "untested"; public String testedStamp; public String testedAt; public Long testedSourceVersion; public String testedRevisionId; public Long testedRevisionNumber; public String revisionId; public Long revisionNumber; public long revisionSeq; public List<String> outputFields = List.of(); public String lastTest; public boolean published; public String publishedAt; public String publishedStamp; public String publishedRevisionId; public Long publishedRevisionNumber; public PublishedSnapshot publishedSnapshot; public String responseScript = ""; public String responseEncoding = "legacy"; public String responseShape = "rows"; public String responseTemplate = ""; public String successCode = "0000"; public String successMessage = "成功"; public String failureCode = "9999"; public String failureMessage = "失败"; public String createdAt; public String updatedAt; public long rowVersion = 1L; public List<PublishedSnapshot> revisionHistory = new ArrayList<>();
    Endpoint(String id, String appId, String name, String path, String method, String contentType, String datasourceId, String jsonExample, List<Param> params, String sql, int timeoutSec, int maxReturnRows, int maxAffectedRows, String createdAt) { this.id = id; this.appId = appId; this.name = name; this.path = path; this.method = method; this.contentType = contentType; this.datasourceId = datasourceId; this.jsonExample = jsonExample; this.params = params; this.sql = sql; this.timeoutSec = timeoutSec; this.maxReturnRows = maxReturnRows; this.maxAffectedRows = maxAffectedRows; this.createdAt = createdAt; this.updatedAt = createdAt; this.revisionId = java.util.UUID.randomUUID().toString(); this.rowVersion = 1L; this.revisionHistory = new ArrayList<>(); }
}
