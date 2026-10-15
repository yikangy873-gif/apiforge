package com.lingye.server.bootstrap.web;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 阶段3：Boot 已挂管理/正式 API（委托 Platform）；18080 演示双轨保留。
 * 下线约定骨架：已拿到快照的在途跑完，新请求 410 —— 完整切换放后续阶段。
 */
@RestController
public class InfraController {
    private final Path dataDir;

    public InfraController(Path lingyeDataDirectory) {
        this.dataDir = lingyeDataDirectory;
    }

    @GetMapping("/api/admin/infra/info")
    public Map<String, Object> info() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("entry", "boot");
        body.put("phase", "3-core-migration");
        body.put("dataDir", dataDir.toString());
        body.put("openPathPrefix", "/api/open/{code}{path}");
        body.put("offlinePolicy", "in-flight-with-snapshot-finish; new-requests-410");
        body.put("auth", "disabled-this-round");
        body.put("pathModes", List.of("prefixed", "custom"));
        body.put("customRequestPath", true);
        body.put("successHttpStatusRange", "200-299");
        body.put("successHttpStatusExcludes", List.of(204, 205));
        return body;
    }
}
