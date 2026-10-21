package com.lingye.server.files;

import com.lingye.server.RuleException;
import com.lingye.server.bootstrap.web.ApiError;
import com.lingye.server.http.ResponseIoGuard;
import com.lingye.server.support.RequestIds;
import com.sun.net.httpserver.HttpExchange;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.tomcat.util.http.fileupload.FileItem;
import org.apache.tomcat.util.http.fileupload.FileUpload;
import org.apache.tomcat.util.http.fileupload.FileUploadException;
import org.apache.tomcat.util.http.fileupload.InvalidFileNameException;
import org.apache.tomcat.util.http.fileupload.UploadContext;
import org.apache.tomcat.util.http.fileupload.disk.DiskFileItemFactory;
import org.apache.tomcat.util.http.fileupload.impl.SizeException;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import tools.jackson.databind.ObjectMapper;

/** File resources on the current Main/ContractServer JDK HTTP transport. */
public final class FileResourceLegacyHttp {
    private final FileResourceService files;
    private final ResponseIoGuard responseIo;
    private final Path temporaryRoot;
    private final ObjectMapper mapper = new ObjectMapper();

    public FileResourceLegacyHttp(FileResourceService files, ResponseIoGuard responseIo) {
        this(files, responseIo, files.multipartRoot());
    }

    FileResourceLegacyHttp(FileResourceService files, ResponseIoGuard responseIo, Path temporaryRoot) {
        this.files = files;
        this.responseIo = responseIo;
        this.temporaryRoot = temporaryRoot;
    }

    public static boolean matchesPath(String path) {
        return path != null && (path.equals("/api/files") || path.startsWith("/api/files/"));
    }

    public boolean matches(String path) { return matchesPath(path); }

    public void handle(HttpExchange exchange, String requestId) throws IOException {
        String authorization = authorization(exchange);
        FileResource resource;
        Path content = null;
        boolean upload = false;
        try {
            // Authentication must precede even obtaining the request input stream.
            files.authorize(authorization);
            String path = exchange.getRequestURI().getPath();
            if ("POST".equals(exchange.getRequestMethod()) && "/api/files".equals(path)) {
                upload = true;
                try (var reservation = files.reserveUpload(authorization)) { resource = upload(exchange, authorization); }
            } else if ("GET".equals(exchange.getRequestMethod()) && "/api/files/storage/status".equals(path)) {
                writeJson(exchange, 200, files.storageStatus(authorization), requestId);
                return;
            } else if ("DELETE".equals(exchange.getRequestMethod()) && path.startsWith("/api/files/")) {
                files.delete(authorization, path.substring("/api/files/".length()));
                writeJson(exchange, 200, java.util.Map.of("deleted", true), requestId);
                return;
            } else if ("GET".equals(exchange.getRequestMethod()) && path.startsWith("/api/files/")) {
                String id = path.substring("/api/files/".length());
                resource = files.metadata(authorization, id);
                content = files.contentPath(authorization, id);
            } else {
                throw RuleException.notFound("文件接口不存在");
            }
        } catch (RuleException error) {
            writeError(exchange, error, requestId);
            return;
        }
        // Keep response I/O errors outside the error serializer: headers may already have been sent.
        if (upload) {
            exchange.getResponseHeaders().set("Location", resource.downloadUrl());
            writeJson(exchange, 201, resource, requestId);
        } else {
            download(exchange, resource, content, requestId);
        }
    }

    private FileResource upload(HttpExchange exchange, String authorization) {
        long max = files.properties().getMaxBytes();
        long requestMax = max > Long.MAX_VALUE - 1024 * 1024 ? Long.MAX_VALUE : max + 1024 * 1024;
        long length = contentLength(exchange);
        if (length > requestMax) throw tooLarge();
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        try {
            if (type == null || !MediaType.MULTIPART_FORM_DATA.isCompatibleWith(MediaType.parseMediaType(type))) throw invalidUpload();
        } catch (IllegalArgumentException malformed) {
            throw invalidUpload();
        }
        Path repository = null;
        List<FileItem> items = List.of();
        try {
            repository = Files.createTempDirectory(temporaryRoot, "lingye-file-upload-");
            var parser = new FileUpload();
            parser.setFileItemFactory(new DiskFileItemFactory(0, repository.toFile()));
            parser.setHeaderEncoding(StandardCharsets.UTF_8.name());
            parser.setFileSizeMax(max);
            parser.setSizeMax(requestMax);
            parser.setFileCountMax(1);
            parser.setPartHeaderSizeMax(8192);
            items = parser.parseRequest(new UploadContext() {
                public String getCharacterEncoding() { return StandardCharsets.UTF_8.name(); }
                public String getContentType() { return type; }
                public long contentLength() { return length; }
                public InputStream getInputStream() {
                    // Parser limit rejection may close its input. JDK close implicitly drains it,
                    // so defer ownership to the bounded response/discard path instead.
                    return new FilterInputStream(exchange.getRequestBody()) {
                        @Override public void close() {}
                    };
                }
            });
            if (items.size() != 1) throw invalidUpload();
            FileItem item = items.getFirst();
            if (item.isFormField() || !"file".equals(item.getFieldName()) || item.getSize() == 0) throw invalidUpload();
            try (InputStream input = item.getInputStream()) {
                return files.store(authorization, item.getName(), item.getContentType(), item.getSize(), input);
            }
        } catch (SizeException oversized) {
            throw tooLarge();
        } catch (FileUploadException | InvalidFileNameException | IllegalArgumentException malformed) {
            throw invalidUpload();
        } catch (IOException failure) {
            throw new RuleException(500, "文件存储失败", null, null, null, null, "FILE_STORAGE_ERROR");
        } finally {
            // parseRequest deletes partial items on failure; completed items are ours to delete.
            for (FileItem item : items) item.delete();
            if (repository != null) {
                try { Files.deleteIfExists(repository); } catch (IOException ignored) {}
            }
        }
    }

    private void download(HttpExchange exchange, FileResource resource, Path content, String requestId) throws IOException {
        try (InputStream input = Files.newInputStream(content);
             var scope = responseIo.scope(() -> abort(exchange))) {
            scope.armWrite();
            var headers = exchange.getResponseHeaders();
            headers.set(RequestIds.HEADER, requestId);
            headers.set("Content-Type", concreteContentType(resource.contentType()));
            headers.set("Content-Disposition", ContentDisposition.attachment().filename(resource.filename(), StandardCharsets.UTF_8).build().toString());
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Cache-Control", "no-store");
            headers.set("Connection", "close");
            exchange.sendResponseHeaders(200, resource.size());
            input.transferTo(scope.output(exchange.getResponseBody()));
            exchange.getResponseBody().flush();
            // GET bodies are unsupported; do not let a peer stall close-time implicit draining.
            responseIo.discardRejectedBody(exchange.getRequestBody(), scope);
            exchange.close();
            scope.check();
        }
    }

    private void writeError(HttpExchange exchange, RuleException error, String requestId) throws IOException {
        if (error.status == 401) exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
        writeJson(exchange, error.status, ApiError.of(error.resolvedCode(), error.getMessage(), requestId, error.field), requestId);
    }

    private void writeJson(HttpExchange exchange, int status, Object body, String requestId) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(body);
        try (var scope = responseIo.scope(() -> abort(exchange))) {
            scope.armWrite();
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set(RequestIds.HEADER, requestId);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("Connection", "close");
            exchange.sendResponseHeaders(status, bytes.length);
            scope.output(exchange.getResponseBody()).write(bytes);
            exchange.getResponseBody().flush();
            // Multipart epilogues can leave bytes after a valid final boundary as well.
            responseIo.discardRejectedBody(exchange.getRequestBody(), scope);
            exchange.close();
            scope.check();
        }
    }

    private static String authorization(HttpExchange exchange) {
        List<String> values = exchange.getRequestHeaders().get("Authorization");
        return values != null && values.size() == 1 ? values.getFirst() : null;
    }

    private static long contentLength(HttpExchange exchange) {
        String value = exchange.getRequestHeaders().getFirst("Content-Length");
        if (value == null) return -1;
        try { return Long.parseLong(value); }
        catch (NumberFormatException invalid) { throw invalidUpload(); }
    }

    private static String concreteContentType(String value) {
        try {
            MediaType type = MediaType.parseMediaType(value);
            if (type.isConcrete()) return type.toString();
        } catch (IllegalArgumentException ignored) {}
        return MediaType.APPLICATION_OCTET_STREAM_VALUE;
    }

    private static RuleException invalidUpload() {
        return new RuleException(400, "请上传一个非空的 file 文件字段", "file", null, null, null, "INVALID_FILE_UPLOAD");
    }
    private static RuleException tooLarge() {
        return new RuleException(413, "文件超过大小限制", null, "maxBytes", null, null, "FILE_TOO_LARGE");
    }

    private static void abort(HttpExchange exchange) {
        boolean interrupted = Thread.currentThread().isInterrupted();
        Thread.currentThread().interrupt();
        try { exchange.close(); }
        finally { if (!interrupted) Thread.interrupted(); }
    }
}
