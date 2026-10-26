package com.lingye.server.bootstrap.web;

import com.lingye.server.contract.Platform;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * 基础设施信息（数据目录、对外端口）。
 * 下线约定骨架：已拿到快照的在途跑完，新请求 410 —— 完整切换放后续阶段。
 */
@RestController
public class InfraController {
    private final Path dataDir;
    private final Platform platform;

    public InfraController(Path lingyeDataDirectory, Platform platform) {
        this.dataDir = lingyeDataDirectory;
        this.platform = platform;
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

    /** 管理路径。对外业务端口由门禁拒绝，不在这里区分通道。 */
    @GetMapping("/api/admin/infra/transport")
    public Map<String, Object> transport() {
        return platform.publicTransport();
    }

    /** 幂等记录容量、结果未知记录与过期清理状态；不返回任何键、请求或响应内容。 */
    @GetMapping("/api/admin/infra/idempotency")
    public Map<String, Object> idempotency() {
        return platform.idempotencyStatus();
    }

    /** 在线修改幂等存储容量；所有实例立即按新容量准入，环境变量只用于新建存储。 */
    @PostMapping("/api/admin/infra/idempotency/capacity")
    public Map<String, Object> idempotencyCapacity(@RequestBody JsonNode body) {
        return platform.reconfigureIdempotency(body);
    }
}
