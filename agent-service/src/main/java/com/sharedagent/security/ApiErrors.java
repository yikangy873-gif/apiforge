package com.sharedagent.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

@RestControllerAdvice
public final class ApiErrors {
    private static final String REQUEST_ID = ApiErrors.class.getName() + ".requestId";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, String>> handleApi(ApiException failure, HttpServletRequest request) {
        return ResponseEntity.status(failure.status()).header("Cache-Control", "no-store")
                .body(body(failure.code(), failure.getMessage(), request));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> handleUnreadable(HttpMessageNotReadableException failure, HttpServletRequest request) {
        return handleApi(new ApiException(400, "INVALID_JSON", "The JSON request body is invalid."), request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleUnexpected(Exception failure, HttpServletRequest request) {
        if (failure instanceof ErrorResponse springFailure) {
            int status = springFailure.getStatusCode().value();
            if (status >= 400 && status < 500) {
                String code = switch (status) {
                    case 400 -> "INVALID_REQUEST";
                    case 404 -> "NOT_FOUND";
                    case 405 -> "METHOD_NOT_ALLOWED";
                    case 415 -> "UNSUPPORTED_MEDIA_TYPE";
                    default -> "REQUEST_REJECTED";
                };
                return handleApi(new ApiException(status, code, "The request could not be accepted."), request);
            }
        }
        return handleApi(internalError(), request);
    }

    static void initializeRequestId(HttpServletRequest request, HttpServletResponse response) {
        String requestId = UUID.randomUUID().toString();
        request.setAttribute(REQUEST_ID, requestId);
        response.setHeader("X-Request-ID", requestId);
    }

    static void write(HttpServletRequest request, HttpServletResponse response, ApiException failure) throws IOException {
        if (response.isCommitted()) return;
        response.setStatus(failure.status());
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json");
        response.setHeader("Cache-Control", "no-store");
        response.getWriter().write(JSON.writeValueAsString(body(failure.code(), failure.getMessage(), request)));
        response.getWriter().flush();
    }

    static ApiException internalError() { return new ApiException(500, "INTERNAL_ERROR", "The request could not be completed."); }

    private static Map<String, String> body(String code, String message, HttpServletRequest request) {
        Object existing = request.getAttribute(REQUEST_ID);
        String requestId = existing instanceof String value ? value : UUID.randomUUID().toString();
        request.setAttribute(REQUEST_ID, requestId);
        return Map.of("code", code, "message", message, "requestId", requestId);
    }
}
