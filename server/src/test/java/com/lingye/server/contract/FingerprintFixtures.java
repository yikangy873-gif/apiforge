package com.lingye.server.contract;

import java.util.List;
import tools.jackson.databind.ObjectMapper;

/** 配置指纹金标准用例（ConfigFingerprintTest）：覆盖默认脚本、带参数/数据源/自定义路由/协议、流程（键序打乱）、无数据源。 */
final class FingerprintFixtures {
    private FingerprintFixtures() {}

    static List<Platform.Endpoint> endpoints() throws Exception {
        ObjectMapper json = new ObjectMapper();
        Platform.Endpoint plain = new Platform.Endpoint("plain", "app", "plain", "/a", "POST", "application/json", "ds-1", "",
                List.of(), "SELECT 1", 5, 1000, 1, "2026-10-21T00:00:00+08:00");

        Platform.Param id = new Platform.Param("id", "id", "integer", true, false, false, null, "编号", 7, null, "data.id");
        Platform.Endpoint rich = new Platform.Endpoint("rich", "app", "rich", "/partner/rich", "PUT", "application/json", "ds-2",
                "{\"data\":{\"id\":7}}", List.of(id), "UPDATE t SET n = :id WHERE id = :id", 30, 50, 3, "2026-10-21T00:00:00+08:00");
        rich.pathMode = EndpointRoutePolicy.CUSTOM;
        rich.successHttpStatus = 201;
        rich.transport = "http";
        rich.responseEncoding = "structured";
        rich.responseShape = "object";
        rich.responseTemplate = "{\"n\":\"${n}\"}";
        rich.responseScript = "return [ok: true]";
        rich.successCode = "OK";
        rich.successMessage = "好";
        rich.failureCode = "ERR";
        rich.failureMessage = "坏";

        Platform.Endpoint flow = new Platform.Endpoint("flow", "app", "flow", "/flow", "POST", "application/json", "ds-3", "",
                List.of(), "", 10, 100, 1, "2026-10-21T00:00:00+08:00");
        flow.mode = "workflow";
        flow.workflow = json.readTree("{\"steps\":[{\"z\":1,\"a\":{\"y\":2,\"b\":3}}],\"version\":1}");
        flow.responseMapping = json.readTree("{\"rows\":{\"ref\":\"$.steps[0]\"},\"code\":\"0000\"}");
        flow.transport = "both";

        Platform.Endpoint groovyOnly = new Platform.Endpoint("groovy-only", "app", "groovy", "/ping", "POST", "application/json", null, "",
                List.of(), "", 5, 1000, 1, "2026-10-21T00:00:00+08:00");
        groovyOnly.responseScript = "return [ok: true]";
        return List.of(plain, rich, flow, groovyOnly);
    }
}
