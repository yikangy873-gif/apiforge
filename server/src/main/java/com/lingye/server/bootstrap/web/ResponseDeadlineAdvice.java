package com.lingye.server.bootstrap.web;

import com.lingye.server.http.ResponseIoGuard;
import java.io.UncheckedIOException;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/** Starts after the controller/SQL returns, before the selected converter begins serialization. */
@ControllerAdvice
public final class ResponseDeadlineAdvice implements ResponseBodyAdvice<Object> {
    static final String SCOPE = ResponseDeadlineAdvice.class.getName() + ".scope";
    @Override public boolean supports(MethodParameter type, Class<? extends HttpMessageConverter<?>> converter) { return true; }
    @Override public Object beforeBodyWrite(Object body, MethodParameter type, MediaType contentType,
            Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
        if (request instanceof ServletServerHttpRequest servlet
                && servlet.getServletRequest().getAttribute(SCOPE) instanceof ResponseIoGuard.Scope scope) {
            try { scope.armWrite(); }
            catch (java.io.IOException error) { throw new UncheckedIOException(error); }
        }
        return body;
    }
}
