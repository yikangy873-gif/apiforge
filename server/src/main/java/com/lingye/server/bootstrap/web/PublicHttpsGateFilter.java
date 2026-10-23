package com.lingye.server.bootstrap.web;

import com.lingye.server.RuleException;
import com.lingye.server.contract.Platform;
import com.lingye.server.http.InvocationChannel;
import com.lingye.server.http.PublicBusinessAccess;
import com.lingye.server.support.RequestIds;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/** 来自对外 HTTPS 或对外 HTTP 端口的请求，除已发布业务接口外一律 404，不进入管理、静态资源或 actuator。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public final class PublicHttpsGateFilter extends OncePerRequestFilter {
    private final Platform platform;
    private final PublicHttpsConnector https;
    private final PublicHttpConnector http;
    private final ObjectMapper json = new ObjectMapper();

    public PublicHttpsGateFilter(Platform platform, PublicHttpsConnector https, PublicHttpConnector http) {
        this.platform = platform;
        this.https = https;
        this.http = http;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        InvocationChannel channel = channel(request);
        if (channel == null) {
            chain.doFilter(request, response);
            return;
        }
        request.setAttribute(InvocationChannel.ATTRIBUTE, channel);
        String requestId = RequestIdFilter.current(request);
        if (requestId == null) requestId = RequestIds.resolve(request.getHeader(RequestIds.HEADER));
        try {
            if (!PublicBusinessAccess.permitted(request.getMethod(), path(request), platform)) {
                platform.recordRejection(channel, PublicBusinessAccess.NOT_FOUND_CODE);
                reject(response, requestId);
                return;
            }
        } catch (RuleException error) {
            // 无法确认已发布时不放行，避免落到管理路由；沿用业务错误码，不进入 MVC。
            platform.recordRejection(channel, error.resolvedCode());
            write(response, error.status, error.resolvedCode(), error.getMessage(), requestId);
            return;
        } catch (RuntimeException error) {
            platform.recordRejection(channel, PublicBusinessAccess.NOT_FOUND_CODE);
            reject(response, requestId);
            return;
        }
        chain.doFilter(request, response);
    }

    private InvocationChannel channel(HttpServletRequest request) {
        if (https.accepts(request)) return InvocationChannel.PUBLIC_HTTPS;
        if (http.accepts(request)) return InvocationChannel.PUBLIC_HTTP;
        return null;
    }

    private static String path(HttpServletRequest request) {
        String raw = request.getRequestURI();
        if (raw != null && PublicBusinessAccess.unsafe(raw)) return raw;
        String servlet = request.getServletPath();
        String info = request.getPathInfo();
        String combined = (servlet == null ? "" : servlet) + (info == null ? "" : info);
        if (!combined.isBlank()) return combined;
        return raw == null || raw.isBlank() ? "/" : raw;
    }

    private void reject(HttpServletResponse response, String requestId) throws IOException {
        write(response, 404, PublicBusinessAccess.NOT_FOUND_CODE, PublicBusinessAccess.NOT_FOUND_MESSAGE, requestId);
    }

    private void write(HttpServletResponse response, int status, String code, String message, String requestId) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("requestId", requestId);
        response.setStatus(status);
        response.setContentType("application/json; charset=utf-8");
        response.setCharacterEncoding("UTF-8");
        response.setHeader(RequestIds.HEADER, requestId);
        response.getOutputStream().write(json.writeValueAsBytes(body));
    }
}
