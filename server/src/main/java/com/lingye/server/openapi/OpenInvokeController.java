package com.lingye.server.openapi;

import com.lingye.server.bootstrap.web.RequestIdFilter;
import com.lingye.server.contract.Platform;
import com.lingye.server.http.InvocationChannel;
import com.lingye.server.support.RequestIds;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.NullNode;

/**
 * 正式调用入口（Boot）。/api/open/** 仍走这里；其它已发布路径由 PublishedRouteHandlerMapping 承接。
 * 两参数 invoke 保留给直接调用，不使用 UrlPathHelper。
 */
@RestController
public class OpenInvokeController {
    private final Platform platform;

    public OpenInvokeController(Platform platform) {
        this.platform = platform;
    }

    @RequestMapping(value = "/api/open/**", method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.DELETE})
    public ResponseEntity<?> invoke(HttpServletRequest request) throws java.io.IOException {
        String rawPath = request.getRequestURI();
        byte[] bytes = request.getInputStream().readNBytes(1_000_001);
        return respond(platform.openHttp(channel(request), request.getMethod(), rawPath, new String(bytes, StandardCharsets.UTF_8), request.getQueryString(), headers(request), request.getRemoteAddr(), RequestIdFilter.current(request)), RequestIdFilter.current(request));
    }

    /** 供 WorkflowContextBudgetTest 直接调用。只使用 getRequestURI，不解析原始报文。 */
    public ResponseEntity<?> invoke(HttpServletRequest request, JsonNode body) {
        String requestId = RequestIdFilter.current(request);
        return respond(platform.openPrepared(channel(request), request.getMethod(), request.getRequestURI(), body, request.getQueryString(), headers(request), request.getRemoteAddr(), requestId), requestId);
    }

    private static InvocationChannel channel(HttpServletRequest request) {
        return InvocationChannel.from(request.getAttribute(InvocationChannel.ATTRIBUTE));
    }

    static ResponseEntity<?> respond(Platform.InvocationResponse response, String requestId) {
        boolean error = response.status() < 200 || response.status() >= 300;
        Object body = error ? RequestIds.attach(response.body(), requestId) : response.body();
        return ResponseEntity.status(response.status()).body(body == null ? NullNode.getInstance() : body);
    }

    public static Map<String, Object> headers(HttpServletRequest request) {
        if (request.getHeaderNames() == null) return Map.of();
        return com.lingye.server.http.InvocationRequestIdentity.headers(
                java.util.Collections.list(request.getHeaderNames()), name -> {
                    var values = request.getHeaders(name);
                    if (values != null) return java.util.Collections.list(values);
                    String value = request.getHeader(name);
                    return value == null ? java.util.List.of() : java.util.List.of(value);
                });
    }
}
