package com.lingye.server.contract;

import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** 发布时不可变调用快照（单次调用只用这份）。 */
public final class PublishedSnapshot {
    ResponseRenderer.Config responseConfig() {
        return new ResponseRenderer.Config(responseShape, responseTemplate, successCode, successMessage, failureCode, failureMessage, responseEncoding, responseScript);
    }
    public String mode="script"; public JsonNode workflow, responseMapping, frozenWorkflow;
    ObjectNode frozenSource;
    ObjectNode extensions;
    public Long revisionNumber;
    public String pathMode = EndpointRoutePolicy.PREFIXED;
    public int successHttpStatus = 200;
    public String transport = com.lingye.server.http.EndpointTransport.HTTPS;
    public String responseScript = ""; public final String revisionId; public final String stamp; public final String method; public final String path; public final String contentType; public final String datasourceId; public final String sql; public final List<Param> params; public final int timeoutSec; public final int maxReturnRows; public final int maxAffectedRows; public final String responseEncoding; public final String responseShape; public final String responseTemplate; public final String successCode; public final String successMessage; public final String failureCode; public final String failureMessage; public final String jsonExample;
    public PublishedSnapshot(String revisionId, String stamp, String method, String path, String contentType, String datasourceId, String sql, List<Param> params, int timeoutSec, int maxReturnRows, int maxAffectedRows, String responseShape, String responseTemplate, String successCode, String successMessage, String failureCode, String failureMessage, String jsonExample, String responseEncoding) {
        this.revisionId = revisionId; this.stamp = stamp; this.method = method; this.path = path; this.contentType = contentType; this.datasourceId = datasourceId; this.sql = sql; this.params = params; this.timeoutSec = timeoutSec; this.maxReturnRows = maxReturnRows; this.maxAffectedRows = maxAffectedRows; this.responseShape = responseShape; this.responseTemplate = responseTemplate; this.successCode = successCode; this.successMessage = successMessage; this.failureCode = failureCode; this.failureMessage = failureMessage; this.jsonExample = jsonExample; this.responseEncoding = responseEncoding;
    }
}
