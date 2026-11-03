package com.funkb.platform.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class LocalFileStore {

    private final Path baseDir;

    public LocalFileStore(StorageProperties properties) {
        this.baseDir = properties.localDir().toAbsolutePath().normalize();
    }

    public String save(long tenantId, UUID knowledgeId, String extension, byte[] content) {
        if (extension == null || !extension.matches("[a-z0-9]{1,10}")) {
            throw new IllegalArgumentException("unsupported extension");
        }
        Path dir = baseDir.resolve(Long.toString(tenantId)).resolve(knowledgeId.toString()).normalize();
        if (!dir.startsWith(baseDir)) {
            throw new IllegalArgumentException("invalid storage path");
        }
        String filename = UUID.randomUUID() + "." + extension;
        Path target = dir.resolve(filename);
        try {
            Files.createDirectories(dir);
            Files.write(target, content);
        } catch (IOException ex) {
            throw new IllegalStateException("failed to store file", ex);
        }
        return "local://" + tenantId + "/" + knowledgeId + "/" + filename;
    }

    public byte[] read(String storedPath) {
        Path target = resolveStored(storedPath);
        try {
            return Files.readAllBytes(target);
        } catch (IOException ex) {
            throw new IllegalStateException("failed to read stored file", ex);
        }
    }

    private Path resolveStored(String storedPath) {
        if (storedPath == null || !storedPath.startsWith("local://")) {
            throw new IllegalArgumentException("unsupported storage path");
        }
        String relative = storedPath.substring("local://".length());
        Path target = baseDir.resolve(relative).normalize();
        if (!target.startsWith(baseDir) || !Files.isRegularFile(target)) {
            throw new IllegalArgumentException("stored file is missing");
        }
        return target;
    }

    public void delete(String storedPath) {
        Path target;
        try {
            target = resolveStored(storedPath);
        } catch (IllegalArgumentException ex) {
            return;
        }
        try {
            Files.deleteIfExists(target);
        } catch (IOException ex) {
            throw new IllegalStateException("failed to delete stored file", ex);
        }
    }
}
