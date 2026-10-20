package com.lingye.server.files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.lingye.server.RuleException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.multipart.MultipartFile;

class FileResourceControllerTest {
    private static final String AUTH = "Bearer secret";

    @Test
    void uploadReturnsCreatedMetadataAndDownloadReturnsOriginalBytes(@TempDir Path dir) throws Exception {
        FileResourceService service = new FileResourceService(new FileResourceProperties(dir, 32, "secret"));
        FileResourceController controller = new FileResourceController(service);

        ResponseEntity<FileResource> uploaded = controller.upload(AUTH,
                new StubMultipartFile("hello.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8)));
        assertEquals(201, uploaded.getStatusCode().value());
        assertEquals("/api/files/" + uploaded.getBody().id(), uploaded.getHeaders().getFirst("Location"));

        ResponseEntity<Resource> downloaded = controller.download(AUTH, uploaded.getBody().id());
        assertEquals(200, downloaded.getStatusCode().value());
        assertEquals("text/plain", downloaded.getHeaders().getContentType().toString());
        assertEquals("attachment", downloaded.getHeaders().getContentDisposition().getType());
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), downloaded.getBody().getInputStream().readAllBytes());
    }

    @Test
    void uploadAndDownloadRequireBearerToken(@TempDir Path dir) {
        FileResourceService service = new FileResourceService(new FileResourceProperties(dir, 32, "secret"));
        FileResourceController controller = new FileResourceController(service);
        StubMultipartFile file = new StubMultipartFile("hello.txt", "text/plain", new byte[]{1});

        assertEquals(401, assertThrows(RuleException.class, () -> controller.upload(null, file)).status);
        assertEquals(401, assertThrows(RuleException.class, () -> controller.download("Bearer wrong", "00000000-0000-0000-0000-000000000000")).status);
    }

    @Test
    void downloadCannotReadUnknownId(@TempDir Path dir) {
        FileResourceController controller = new FileResourceController(
                new FileResourceService(new FileResourceProperties(dir, 32, "secret")));

        assertEquals(404, assertThrows(RuleException.class,
                () -> controller.download(AUTH, "00000000-0000-0000-0000-000000000000")).status);
    }

    @Test
    void rejectedUploadClosesOpenedStreamAndUnauthorizedUploadNeverOpensIt(@TempDir Path dir) {
        var controller = new FileResourceController(new FileResourceService(new FileResourceProperties(dir, 1, "secret")));
        var opened = new java.util.concurrent.atomic.AtomicBoolean();
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        var file = new StubMultipartFile("large.bin", null, new byte[]{1, 2}) {
            @Override public InputStream getInputStream() {
                opened.set(true);
                return new ByteArrayInputStream(getBytes()) {
                    @Override public void close() { closed.set(true); }
                };
            }
        };
        assertEquals(401, assertThrows(RuleException.class, () -> controller.upload(null, file)).status);
        assertEquals(false, opened.get());
        assertEquals(413, assertThrows(RuleException.class, () -> controller.upload(AUTH, file)).status);
        assertEquals(true, opened.get());
        assertEquals(true, closed.get());
    }

    @Test
    void wildcardContentTypeDownloadsAsBinary(@TempDir Path dir) throws Exception {
        var controller = new FileResourceController(new FileResourceService(new FileResourceProperties(dir, 16, "secret")));
        var uploaded = controller.upload(AUTH, new StubMultipartFile("x", "text/*", new byte[]{42}));
        assertEquals("application/octet-stream", controller.download(AUTH, uploaded.getBody().id()).getHeaders().getContentType().toString());
    }

    private static class StubMultipartFile implements MultipartFile {
        private final String filename;
        private final String contentType;
        private final byte[] bytes;

        private StubMultipartFile(String filename, String contentType, byte[] bytes) {
            this.filename = filename;
            this.contentType = contentType;
            this.bytes = bytes;
        }

        @Override public String getName() { return "file"; }
        @Override public String getOriginalFilename() { return filename; }
        @Override public String getContentType() { return contentType; }
        @Override public boolean isEmpty() { return bytes.length == 0; }
        @Override public long getSize() { return bytes.length; }
        @Override public byte[] getBytes() { return bytes.clone(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(bytes); }
        @Override public void transferTo(java.io.File destination) throws IOException { Files.write(destination.toPath(), bytes); }
    }
}
