package com.lingye.server.files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.lingye.server.RuleException;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileResourceServiceTest {
    private static final String AUTH = "Bearer secret";

    @Test
    void storesMetadataAndBytesAndReadsThemBack(@TempDir Path dir) throws Exception {
        FileResourceService service = service(dir, 32);
        FileResource metadata = service.store(AUTH, "../hello.txt", "text/plain", 5,
                new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)));

        assertEquals("hello.txt", metadata.filename());
        assertEquals("text/plain", metadata.contentType());
        assertEquals(5, metadata.size());
        assertEquals(64, metadata.sha256().length());
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(service.contentPath(AUTH, metadata.id())));
        assertEquals(2, countEntries(service.root()));
    }

    @Test
    void rejectsMissingOrWrongBearerToken(@TempDir Path dir) {
        FileResourceService service = service(dir, 32);

        assertEquals(401, assertThrows(RuleException.class, () -> service.authorize(null)).status);
        assertEquals(401, assertThrows(RuleException.class, () -> service.authorize("Bearer wrong")).status);
        assertEquals(401, assertThrows(RuleException.class, () -> service.authorize("Basic secret")).status);
    }

    @Test
    void rejectsContentBeyondConfiguredLimitAndLeavesNoPartialFile(@TempDir Path dir) throws Exception {
        FileResourceService service = service(dir, 4);

        RuleException error = assertThrows(RuleException.class, () -> service.store(
                AUTH, "x.bin", "application/octet-stream", 5,
                new ByteArrayInputStream(new byte[]{1, 2, 3, 4, 5})));

        assertEquals(413, error.status);
        assertEquals("FILE_TOO_LARGE", error.code);
        assertEquals(0, countEntries(service.root()));
    }

    @Test
    void rejectsUnknownResourceAndEmptyFile(@TempDir Path dir) throws Exception {
        FileResourceService service = service(dir, 32);

        assertEquals(404, assertThrows(RuleException.class,
                () -> service.contentPath(AUTH, "00000000-0000-0000-0000-000000000000")).status);
        assertEquals(400, assertThrows(RuleException.class,
                () -> service.store(AUTH, "empty.txt", "text/plain", 0, new ByteArrayInputStream(new byte[0]))).status);
    }

    @Test
    void streamLimitAndReadFailureLeaveNoFiles(@TempDir Path dir) throws Exception {
        var service = service(dir, 4);
        assertEquals(413, assertThrows(RuleException.class, () -> service.store(AUTH, "x", null, -1,
                new ByteArrayInputStream(new byte[5]))).status);
        assertEquals(0, countEntries(dir));
        assertEquals(500, assertThrows(RuleException.class, () -> service.store(AUTH, "x", null, -1,
                new java.io.InputStream() { public int read() throws java.io.IOException { throw new java.io.IOException("fixture"); } })).status);
        assertEquals(0, countEntries(dir));
    }

    @Test
    void refusesSymlinkContentAndCorruptMetadata(@TempDir Path dir) throws Exception {
        var service = service(dir, 32);
        var resource = service.store(AUTH, "x.txt", "text/plain", 1, new ByteArrayInputStream(new byte[]{42}));
        Path data = dir.resolve(resource.id() + ".bin");
        Path other = dir.resolve("outside.txt");
        Files.writeString(other, "private");
        Files.delete(data);
        Files.createSymbolicLink(data, other);
        assertEquals(404, assertThrows(RuleException.class, () -> service.contentPath(AUTH, resource.id())).status);
        Files.delete(data);
        Files.write(data, new byte[]{42});
        Files.writeString(dir.resolve(resource.id() + ".json"), "{}");
        assertEquals(404, assertThrows(RuleException.class, () -> service.metadata(AUTH, resource.id())).status);
    }

    @Test
    void persistsAcrossReopenAndDisablesUnconfiguredAccess(@TempDir Path dir) throws Exception {
        var first = service(dir, 32);
        var resource = first.store(AUTH, "x", null, 1, new ByteArrayInputStream(new byte[]{42}));
        assertEquals(resource, service(dir, 32).metadata(AUTH, resource.id()));
        var disabled = new FileResourceService(new FileResourceProperties(dir, 32, ""));
        assertEquals(503, assertThrows(RuleException.class, () -> disabled.authorize(AUTH)).status);
    }

    @Test
    void disabledStoreDoesNotRequireWritableStorage(@TempDir Path dir) throws Exception {
        Path blocked = dir.resolve("not-a-directory");
        Files.writeString(blocked, "fixture");
        var disabled = new FileResourceService(new FileResourceProperties(blocked.resolve("files"), 32, ""));
        assertEquals(503, assertThrows(RuleException.class, () -> disabled.authorize(AUTH)).status);
    }

    private static FileResourceService service(Path dir, long maxBytes) {
        return new FileResourceService(new FileResourceProperties(dir, maxBytes, "secret"));
    }

    private static long countEntries(Path root) throws Exception {
        try (Stream<Path> paths = Files.list(root)) {
            return paths.filter(path -> !path.getFileName().toString().startsWith(".")).count();
        }
    }
}
