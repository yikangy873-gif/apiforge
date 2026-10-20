package com.lingye.server.files;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Independent file resource endpoints; business endpoint JSON contracts do not use these routes. */
@RestController
public final class FileResourceController {
    private final FileResourceService files;

    public FileResourceController(FileResourceService files) {
        this.files = files;
    }

    @PostMapping(path = "/api/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<FileResource> upload(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestPart("file") MultipartFile file) throws IOException {
        files.authorize(authorization);
        if (file == null || file.isEmpty()) {
            throw com.lingye.server.RuleException.bad("文件内容不能为空", "file");
        }
        try (var input = file.getInputStream()) {
            FileResource stored = files.store(authorization, file.getOriginalFilename(), file.getContentType(), file.getSize(), input);
            return ResponseEntity.created(java.net.URI.create(stored.downloadUrl())).body(stored);
        }
    }

    @GetMapping("/api/files/{id}")
    public ResponseEntity<Resource> download(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable String id) {
        FileResource metadata = files.metadata(authorization, id);
        Path path = files.contentPath(authorization, id);
        MediaType contentType = mediaType(metadata.contentType());
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(metadata.filename(), StandardCharsets.UTF_8).build();
        return ResponseEntity.ok()
                .contentType(contentType)
                .contentLength(metadata.size())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(new FileSystemResource(path));
    }

    @GetMapping("/api/files/storage/status")
    public ResponseEntity<java.util.Map<String, Object>> storageStatus(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(files.storageStatus(authorization));
    }

    @DeleteMapping("/api/files/{id}")
    public ResponseEntity<java.util.Map<String, Object>> delete(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable String id) {
        files.delete(authorization, id);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(java.util.Map.of("deleted", true));
    }

    private static MediaType mediaType(String value) {
        try {
            MediaType type = MediaType.parseMediaType(value);
            return type.isConcrete() ? type : MediaType.APPLICATION_OCTET_STREAM;
        }
        catch (RuntimeException ignored) { return MediaType.APPLICATION_OCTET_STREAM; }
    }
}
