package com.lingye.server.files;

import com.lingye.server.RuleException;
import com.lingye.server.bootstrap.web.ApiError;
import com.lingye.server.bootstrap.web.RequestIdFilter;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/** Authenticate before MVC can parse multipart or create temporary upload files. Stays after admission. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 3)
public final class FileResourceAuthFilter extends OncePerRequestFilter {
    private final FileResourceService files;
    private final ObjectMapper json = new ObjectMapper();
    public FileResourceAuthFilter(FileResourceService files) { this.files = files; }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        if (path == null || path.isBlank()) path = request.getRequestURI();
        return !("/api/files".equals(path) || path.startsWith("/api/files/"));
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        try {
            var headers = request.getHeaders("Authorization");
            String header = headers != null && headers.hasMoreElements() ? headers.nextElement() : null;
            if (headers != null && headers.hasMoreElements()) header = null;
            files.authorize(header);
            if ("POST".equals(request.getMethod())) {
                try (var reservation = files.reserveUpload(header)) { chain.doFilter(request, response); }
            } else { chain.doFilter(request, response); }
        } catch (RuleException error) {
            response.setStatus(error.status);
            response.setHeader("Connection", "close");
            response.setHeader("Cache-Control", "no-store");
            if (error.status == 401) response.setHeader("WWW-Authenticate", "Bearer realm=\"files\"");
            response.setContentType("application/json; charset=utf-8");
            response.getOutputStream().write(json.writeValueAsBytes(ApiError.of(error.resolvedCode(), error.getMessage(), RequestIdFilter.current(request))));
            response.flushBuffer();
            return;
        }
    }
}
