package com.lingye.server.openapi;

import com.lingye.server.bootstrap.web.ResponseDeadlineAdvice;
import com.lingye.server.contract.Platform;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.HttpRequestHandler;
import org.springframework.web.servlet.handler.AbstractHandlerMapping;

/** 排在管理控制器之后、静态资源之前。没有已发布 method+path 时返回 null。 */
@Component
public class PublishedRouteHandlerMapping extends AbstractHandlerMapping {
    private final Platform platform;

    public PublishedRouteHandlerMapping(Platform platform) {
        this.platform = platform;
        setOrder(Ordered.LOWEST_PRECEDENCE - 2);
    }

    @Override
    protected Object getHandlerInternal(HttpServletRequest request) {
        String method = request.getMethod();
        if (!java.util.Set.of("GET", "POST", "PUT", "DELETE").contains(method)) return null;
        String rawPath = request.getRequestURI();
        if (!platform.hasPublishedRoute(method, rawPath)) return null;
        HttpRequestHandler handler = (req, res) -> {
            byte[] bytes = req.getInputStream().readNBytes(1_000_001);
            String raw = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            String requestId = com.lingye.server.bootstrap.web.RequestIdFilter.current(req);
            Platform.InvocationResponse response;
            try {
                java.util.Map<String, Object> headers = OpenInvokeController.headers(req);
                response = platform.openHttp(com.lingye.server.http.InvocationChannel.from(req.getAttribute(com.lingye.server.http.InvocationChannel.ATTRIBUTE)), method, rawPath, raw, req.getQueryString(), headers, req.getRemoteAddr(), requestId);
            } catch (com.lingye.server.RuleException error) {
                var mapped = new com.lingye.server.bootstrap.web.GlobalExceptionHandler().rule(error, req);
                response = new Platform.InvocationResponse(mapped.getStatusCode().value(), mapped.getBody());
            }
            ResponseDeadlineAdvice.arm(req);
            boolean error = response.status() < 200 || response.status() >= 300;
            Object out = error ? com.lingye.server.support.RequestIds.attach(response.body(), requestId) : response.body();
            byte[] payload = new tools.jackson.databind.ObjectMapper().writeValueAsBytes(out);
            res.setStatus(response.status());
            res.setContentType("application/json; charset=utf-8");
            if (requestId != null) res.setHeader(com.lingye.server.support.RequestIds.HEADER, requestId);
            res.getOutputStream().write(payload);
        };
        return handler;
    }
}
