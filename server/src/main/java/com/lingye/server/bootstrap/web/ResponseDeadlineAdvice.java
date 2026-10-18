package com.lingye.server.bootstrap.web;

import com.lingye.server.http.ResponseIoGuard;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/** Starts after the controller/SQL returns, before response serialization. */
@ControllerAdvice
public final class ResponseDeadlineAdvice implements ResponseBodyAdvice<Object> {
    static final String SCOPE = ResponseDeadlineAdvice.class.getName() + ".scope";

    /** Direct servlet handlers must arm the same request scope before their manual serialization. */
    public static void arm(HttpServletRequest request) throws IOException {
        if (request.getAttribute(SCOPE) instanceof ResponseIoGuard.Scope scope) scope.armWrite();
    }

    @Override public boolean supports(MethodParameter type, Class<? extends HttpMessageConverter<?>> converter) { return true; }
    @Override public Object beforeBodyWrite(Object body, MethodParameter type, MediaType contentType,
            Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
        if (request instanceof ServletServerHttpRequest servlet) {
            try { arm(servlet.getServletRequest()); }
            catch (IOException error) { throw new UncheckedIOException(error); }
        }
        return body;
    }
}
