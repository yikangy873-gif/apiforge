package com.lingye.server.admin;

import com.lingye.server.RuleException;
import java.lang.reflect.Type;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;
import tools.jackson.databind.JsonNode;

/** 管理接口的 JSON 请求体必须是对象；数组或标量统一按“无法按 JSON 解析”拒绝，业务方法不必各自防御。 */
@ControllerAdvice(assignableTypes = {AdminCompatController.class, MetadataController.class})
public final class AdminJsonObjectAdvice extends RequestBodyAdviceAdapter {
    @Override public boolean supports(MethodParameter parameter, Type targetType, Class<? extends HttpMessageConverter<?>> converter) {
        return JsonNode.class.equals(parameter.getParameterType());
    }

    @Override public Object afterBodyRead(Object body, HttpInputMessage input, MethodParameter parameter, Type targetType,
            Class<? extends HttpMessageConverter<?>> converter) {
        if (body instanceof JsonNode node && !node.isObject()) throw RuleException.bad("无法按 JSON 解析");
        return body;
    }
}
