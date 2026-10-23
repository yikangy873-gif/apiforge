package com.lingye.server.bootstrap.web;

import com.lingye.server.http.RequestAdmission;
import com.lingye.server.http.ResponseIoGuard;
import com.lingye.server.support.RequestIds;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/** Reject overload before MVC binding, custom-route lookup, body reads or any database operation. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public final class RequestAdmissionFilter extends OncePerRequestFilter {
    private final RequestAdmission admission;
    private final ObjectMapper json = new ObjectMapper();
    private final ResponseIoGuard responseIo;
    private final com.lingye.server.contract.Platform platform;

    public RequestAdmissionFilter(Environment environment, com.lingye.server.contract.Platform platform, ResponseIoGuard responseIo) {
        this.responseIo = responseIo;
        this.platform = platform;
        RequestAdmission.Limits defaults = RequestAdmission.Limits.configured();
        admission = new RequestAdmission(new RequestAdmission.Limits(
                environment.getProperty("lingye.http.management-limit", Integer.class, defaults.management()),
                environment.getProperty("lingye.http.execution-limit", Integer.class, defaults.execution()),
                environment.getProperty("lingye.http.published-limit", Integer.class, defaults.published()),
                environment.getProperty("lingye.http.metadata-limit", Integer.class, defaults.metadata()),
                Duration.ofMillis(environment.getProperty("lingye.http.drain-timeout-ms", Long.class, defaults.drainTimeout().toMillis()))));
        platform.configurePublishedCapacity(admission.limits().published());
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // Servlet mapping uses a decoded/normalized path; raw %74est must not evade the test budget.
        // The actual invocation handlers still receive the unchanged raw URI for their route contract.
        String path = request.getServletPath();
        if (path == null || path.isBlank()) path = request.getRequestURI();
        RequestAdmission.Lane lane = RequestAdmission.lane(request.getMethod(), path);
        java.nio.channels.SocketChannel channel = DeadlineHttp11NioProtocol.currentChannel();
        if (channel == null) throw new IllegalStateException("The bounded HTTP response transport is unavailable");
        Runnable abort = () -> {
            try { channel.close(); }
            catch (IOException ignored) { /* The scope also wakes a blocked container thread. */ }
        };
        try (RequestAdmission.Permit permit = admission.tryAcquire(lane)) {
            if (permit == null) {
                // 正式调用并发已满：不逐条记录，计入拒绝计数（入口由 PublicHttpsGateFilter 先行标记）。
                if (lane == RequestAdmission.Lane.PUBLISHED) platform.recordRejection(
                        com.lingye.server.http.InvocationChannel.from(request.getAttribute(com.lingye.server.http.InvocationChannel.ATTRIBUTE)),
                        lane.busyBody().get("code").toString());
                String requestId = RequestIdFilter.current(request);
                if (requestId == null) requestId = RequestIds.resolve(request.getHeader(RequestIds.HEADER));
                try (var scope = responseIo.scope(abort)) {
                    scope.armWrite();
                    byte[] bytes = json.writeValueAsBytes(RequestIds.attach(lane.busyBody(), requestId));
                    response.setStatus(429);
                    response.setHeader("Connection", "close");
                    response.setContentType("application/json; charset=utf-8");
                    response.setHeader(RequestIds.HEADER, requestId);
                    // Tomcat closes the servlet input as soon as Content-Length bytes are written.
                    // Keep its existing chunked framing until the bounded input discard finishes.
                    response.getOutputStream().write(bytes);
                    response.flushBuffer();
                    scope.check();
                    responseIo.discardRejectedBody(request.getInputStream(), scope);
                    if (!scope.expired()) {
                        response.getOutputStream().close();
                        scope.check();
                    }
                }
                return;
            }
            try (var scope = responseIo.scope(abort)) {
                request.setAttribute(ResponseDeadlineAdvice.SCOPE, scope);
                var bounded = new DeadlineServletResponse(response, scope);
                try {
                    chain.doFilter(request, bounded);
                    if (!scope.expired()) bounded.finish();
                } finally { request.removeAttribute(ResponseDeadlineAdvice.SCOPE); }
            }
        }
    }

    @EventListener public void stopAccepting(ContextClosedEvent event) {
        admission.stopAccepting();
        // This event precedes Tomcat's graceful-stop lifecycle. Abort slow writers after our drain budget.
        admission.awaitDrained(admission.limits().drainTimeout());
        responseIo.close();
    }

    @PreDestroy public void drain() {
        admission.stopAccepting();
        admission.awaitDrained(admission.limits().drainTimeout());
        responseIo.close();
    }
}
