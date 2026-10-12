package com.lingye.server.openapi;

import com.lingye.server.RuleException;
import com.lingye.server.bootstrap.web.RequestIdFilter;
import com.lingye.server.contract.Platform;
import com.lingye.server.support.RequestIds;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 正式调用入口（Boot）。可先委托 Platform；切流前 18080 仍服务演示。
 * GET：从 query 绑定参数；POST：从 JSON body。响应头 X-Request-Id 由 RequestIdFilter 写入。
 */
@RestController
public class OpenInvokeController {
    private final Platform platform;
    private final ObjectMapper mapper = new ObjectMapper();

    public OpenInvokeController(Platform platform) {
        this.platform = platform;
    }

    @RequestMapping(value = "/api/open/**", method = {RequestMethod.GET, RequestMethod.POST})
    public ResponseEntity<?> invoke(HttpServletRequest request, @RequestBody(required = false) JsonNode body) {
        String uri = request.getRequestURI();
        String suffix = uri.substring("/api/open/".length());
        JsonNode payload = body == null ? mapper.createObjectNode() : body;
        String query = request.getQueryString();
        String requestId = RequestIdFilter.current(request);
        try {
            Map<String,Object> headers=new LinkedHashMap<>();java.util.Collections.list(request.getHeaderNames()).forEach(k->headers.put(k.toLowerCase(java.util.Locale.ROOT),request.getHeader(k)));
            Object result = platform.openInvoke(request.getMethod(), suffix, payload, request.getRemoteAddr(), query,headers,requestId);
            return ResponseEntity.ok(result);
        } catch (RuleException e) {
            RuleException err = e.errorId == null ? e.withErrorId() : e;
            Object wrapped = platform.openFailure(suffix, err.getMessage(), err.errorId);
            if (wrapped != null) {
                return ResponseEntity.status(err.status).body(RequestIds.attach(wrapped, requestId));
            }
            return ResponseEntity.status(err.status).body(mapish(err, requestId));
        }
    }

    private static Map<String, Object> mapish(RuleException e, String requestId) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("code", e.resolvedCode());
        body.put("message", e.getMessage());
        if (e.field != null) body.put("field", e.field);
        if (e.errorId != null) body.put("errorId", e.errorId);
        body.putAll(e.details);
        if (requestId != null && !requestId.isBlank()) body.putIfAbsent("requestId", requestId);
        return body;
    }
}
