package com.lingye.server.admin;

import com.lingye.server.bootstrap.web.RequestIdFilter;
import com.lingye.server.support.RequestIds;
import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/** 管理接口的对象正文带上 requestId，与工作台依赖的既有响应形状一致。调用日志分页是流式列表，不附加。 */
@ControllerAdvice(assignableTypes = {AdminCompatController.class, MetadataController.class})
@Order(Ordered.LOWEST_PRECEDENCE)
public final class AdminRequestIdAdvice implements ResponseBodyAdvice<Object> {
    @Override public boolean supports(MethodParameter type, Class<? extends HttpMessageConverter<?>> converter) {
        return !"callLogs".equals(type.getMethod() == null ? null : type.getMethod().getName());
    }

    @Override public Object beforeBodyWrite(Object body, MethodParameter type, MediaType contentType,
            Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
        if (!(request instanceof ServletServerHttpRequest servlet)) return body;
        return RequestIds.attach(body, RequestIdFilter.current(servlet.getServletRequest()));
    }
}
