package com.lingye.server.files;

import com.lingye.server.bootstrap.web.ApiError;
import com.lingye.server.bootstrap.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

/** File-only binding errors; existing business error contracts remain untouched. */
@RestControllerAdvice(assignableTypes = FileResourceController.class)
@Order(-1)
public class FileResourceErrors {
    @ExceptionHandler({MultipartException.class, MissingServletRequestPartException.class})
    public ResponseEntity<ApiError> multipart(Exception error, HttpServletRequest request) {
        boolean large = error instanceof MaxUploadSizeExceededException;
        return ResponseEntity.status(large ? 413 : 400).body(ApiError.of(large ? "FILE_TOO_LARGE" : "INVALID_FILE_UPLOAD",
                large ? "文件超过大小限制" : "请提交 multipart/form-data 文件字段 file", RequestIdFilter.current(request)));
    }
}
