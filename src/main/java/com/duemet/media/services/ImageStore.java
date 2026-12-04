package com.duemet.media.services;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

/** Checks and stores one uploaded image (object storage when configured, else local uploads folder). */
@Service
public class ImageStore {

    private final ObjectStorageService storage;

    @Value("${app.upload.dir:uploads}")
    private String uploadDir;

    public ImageStore(ObjectStorageService storage) {
        this.storage = storage;
    }

    /** Returns the public URL. Throws IllegalArgumentException for empty or non-image files. */
    public String store(MultipartFile file, String prefix) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Choose an image to upload.");
        }
        String contentType = file.getContentType() != null ? file.getContentType() : "";
        byte[] bytes = file.getBytes();
        if (!ImageUploadValidator.isAllowed(contentType) || !ImageUploadValidator.hasImageSignature(bytes)) {
            throw new IllegalArgumentException(ImageUploadValidator.rejectionMessage());
        }
        String ext = ImageUploadValidator.extensionFor(contentType);
        if (storage.isConfigured()) {
            return storage.upload(storage.profileFolder(), prefix, contentType, bytes, ext).publicUrl();
        }
        Path dir = Paths.get(uploadDir).toAbsolutePath().normalize().resolve(storage.profileFolder());
        Files.createDirectories(dir);
        String filename = prefix + "-" + UUID.randomUUID() + ext;
        Files.write(dir.resolve(filename), bytes);
        return "/uploads/" + storage.profileFolder() + "/" + filename;
    }

    /** Best-effort removal of an image we stored earlier. */
    public void delete(String url) {
        if (url != null && storage.isConfigured() && url.startsWith("http")) {
            try {
                storage.deleteByPublicUrl(url);
            } catch (RuntimeException ignored) {
                // leave the file; the reference is already gone
            }
        }
    }
}
