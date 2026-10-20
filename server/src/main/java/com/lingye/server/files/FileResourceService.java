package com.lingye.server.files;

import com.lingye.server.RuleException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Bounded local file storage for the independent /api/files resource API. */
@Service
public final class FileResourceService {
    private static final Pattern ID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final int BUFFER_SIZE = 8192;

    private final FileResourceProperties properties;
    private final Path root;
    private final FileStorageGuard storage;
    private final ObjectMapper mapper = new ObjectMapper();

    public FileResourceService(FileResourceProperties properties) {
        this(properties, null);
    }

    @Autowired
    public FileResourceService(FileResourceProperties properties, Path dataDirectory) {
        if (properties == null) throw new IllegalArgumentException("文件服务配置不能为空");
        properties.validate();
        this.properties = properties;
        this.root = properties.resolveStorage(dataDirectory);
        this.storage = new FileStorageGuard(root, properties);
        // Disabled file access must not impose a new storage requirement on existing business APIs.
        if (properties.getAccessToken().isBlank()) return;
        try {
            if (Files.isSymbolicLink(root)) throw new IOException("Unsafe file root");
            Files.createDirectories(root);
        } catch (IOException error) {
            throw storageFailure(error);
        }
    }

    public FileResourceProperties properties() { return properties; }
    Path root() { return root; }

    /** Returns the single configured development principal after validating its bearer credential. */
    String authorize(String authorization) {
        String configured = properties.getAccessToken();
        if (configured == null || configured.isBlank()) {
            throw new RuleException(503, "文件服务未配置访问令牌", null, null, null, null, "FILE_STORAGE_NOT_CONFIGURED");
        }
        if (authorization == null || !authorization.startsWith("Bearer ")) unauthorized();
        String provided = authorization.substring("Bearer ".length()).trim();
        if (provided.isEmpty() || !constantTimeEquals(provided, configured)) unauthorized();
        return "development";
    }

    public FileResource store(String authorization, String originalFilename, String contentType,
                              long declaredSize, InputStream input) {
        authorize(authorization);
        if (input == null) throw RuleException.bad("文件内容不能为空", "file");
        if (declaredSize == 0) throw RuleException.bad("文件内容不能为空", "file");
        if (declaredSize > properties.getMaxBytes()) tooLarge();

        try (var reservation = reserveUpload(authorization)) {
            return storeReserved(originalFilename, contentType, input);
        }
    }

    FileStorageGuard.Lease reserveUpload(String authorization) { authorize(authorization); return storage.upload(); }

    private FileResource storeReserved(String originalFilename, String contentType, InputStream input) {
        String id = UUID.randomUUID().toString();
        Path temporary = null;
        Path content = root.resolve(id + ".bin");
        Path metadata = root.resolve(id + ".json");
        boolean committed = false;
        try {
            temporary = Files.createTempFile(root, id + ".", ".part");
            MessageDigest digest = sha256();
            long size = 0;
            byte[] buffer = new byte[BUFFER_SIZE];
            try (InputStream source = input; var output = Files.newOutputStream(temporary, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                int count;
                while ((count = source.read(buffer)) != -1) {
                    size = Math.addExact(size, count);
                    if (size > properties.getMaxBytes()) tooLarge();
                    digest.update(buffer, 0, count);
                    output.write(buffer, 0, count);
                }
            }
            if (size == 0) throw RuleException.bad("文件内容不能为空", "file");
            moveIntoPlace(temporary, content);
            temporary = null;
            FileResource resource = new FileResource(id, safeFilename(originalFilename), safeContentType(contentType),
                    size, HexFormat.of().formatHex(digest.digest()), Instant.now().toString(), "/api/files/" + id);
            temporary = Files.createTempFile(root, id + ".", ".meta.part");
            Files.writeString(temporary, mapper.writeValueAsString(Map.of(
                    "id", resource.id(), "filename", resource.filename(), "contentType", resource.contentType(),
                    "size", resource.size(), "sha256", resource.sha256(), "createdAt", resource.createdAt(),
                    "downloadUrl", resource.downloadUrl(), "owner", "development")),
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            moveIntoPlace(temporary, metadata);
            temporary = null;
            committed = true;
            return resource;
        } catch (RuleException error) {
            throw error;
        } catch (IOException | ArithmeticException error) {
            throw storageFailure(error);
        } finally {
            if (!committed) {
                deleteQuietly(temporary);
                deleteQuietly(content);
                deleteQuietly(metadata);
            }
        }
    }

    public Map<String, Object> storageStatus(String authorization) {
        authorize(authorization);
        return storage.status();
    }

    public void delete(String authorization, String id) {
        authorize(authorization);
        try (var ignored = storage.lock()) {
            Path content = contentPath(authorization, id);
            // Removing metadata first makes a crash leave an unreferenced, quota-counted binary.
            Files.delete(root.resolve(safeId(id) + ".json"));
            Files.delete(content);
        } catch (IOException failure) { throw storageFailure(failure); }
    }

    Path multipartRoot() {
        if (properties.getAccessToken().isBlank()) return Path.of(System.getProperty("java.io.tmpdir"));
        Path multipart = root.resolve(".multipart");
        try {
            if (Files.isSymbolicLink(multipart)) throw new IOException("Unsafe multipart root");
            Files.createDirectories(multipart);
            return multipart;
        } catch (IOException failure) { throw storageFailure(failure); }
    }

    /** Validates authorization and returns the immutable content path for a resource. */
    Path contentPath(String authorization, String id) {
        authorize(authorization);
        String safeId = safeId(id);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) notFound();
        Path metadataPath = root.resolve(safeId + ".json");
        Path contentPath = root.resolve(safeId + ".bin");
        if (!Files.isRegularFile(metadataPath, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(contentPath, LinkOption.NOFOLLOW_LINKS)) notFound();
        try {
            if (Files.size(metadataPath) > 8192) notFound();
            JsonNode metadata = mapper.readTree(Files.readString(metadataPath));
            if (!"development".equals(metadata.path("owner").asString())) notFound();
            if (!safeId.equals(metadata.path("id").asString())) notFound();
            if (!metadata.path("size").isIntegralNumber() || metadata.path("size").asLong() < 1
                    || metadata.path("size").asLong() != Files.size(contentPath)) notFound();
            if (!metadata.path("sha256").asString().matches("[0-9a-f]{64}")) notFound();
            if (!metadata.path("filename").isString() || !safeFilename(metadata.path("filename").asString()).equals(metadata.path("filename").asString())) notFound();
            Instant.parse(metadata.path("createdAt").asString());
            return contentPath;
        } catch (Exception error) {
            notFound();
            return contentPath;
        }
    }

    FileResource metadata(String authorization, String id) {
        Path content = contentPath(authorization, id);
        try {
            JsonNode node = mapper.readTree(Files.readString(root.resolve(safeId(id) + ".json")));
            return new FileResource(node.path("id").asString(), node.path("filename").asString("upload.bin"),
                    safeContentType(node.path("contentType").asString(null)), node.path("size").asLong(Files.size(content)),
                    node.path("sha256").asString(), node.path("createdAt").asString(),
                    node.path("downloadUrl").asString("/api/files/" + id));
        } catch (Exception error) {
            throw RuleException.notFound("文件不存在");
        }
    }

    private String safeId(String id) {
        if (id == null || !ID.matcher(id).matches()) notFound();
        return id;
    }

    private static String safeFilename(String original) {
        String value = original == null ? "" : original.replace('\\', '/');
        try { value = Path.of(value).getFileName().toString(); }
        catch (RuntimeException ignored) { value = ""; }
        value = value.replaceAll("[\\p{Cntrl}]", "_").trim();
        if (value.isBlank() || ".".equals(value) || "..".equals(value)) value = "upload.bin";
        return value.length() <= 255 ? value : value.substring(0, 255);
    }

    private static String safeContentType(String value) {
        if (value == null || value.isBlank() || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) return "application/octet-stream";
        return value.length() <= 128 ? value : value.substring(0, 128);
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static boolean constantTimeEquals(String left, String right) {
        return MessageDigest.isEqual(left.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                right.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static void moveIntoPlace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(source, target);
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) return;
        try { Files.deleteIfExists(path); } catch (IOException ignored) {}
    }

    private static void unauthorized() { throw new RuleException(401, "未授权访问文件", null, null, null, null, "UNAUTHORIZED"); }
    private static void tooLarge() { throw new RuleException(413, "文件超过大小限制", null, "maxBytes", null, null, "FILE_TOO_LARGE"); }
    private static void notFound() { throw RuleException.notFound("文件不存在"); }
    private static RuleException storageFailure(Exception error) {
        return new RuleException(500, "文件存储失败", null, null, null, null, "FILE_STORAGE_ERROR");
    }
}
