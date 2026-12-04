package com.duemet.billing;

import com.duemet.media.services.ImageUploadValidator;
import com.duemet.media.services.ObjectStorageService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.NoSuchElementException;
import java.util.UUID;

/**
 * Files around direct payments: the customer's payment screenshot (private, only shown through authorised
 * endpoints) and a business's own payment QR image (public, it is meant to be shown to customers).
 */
@Component
public class PaymentFiles {

    static final long MAX_BYTES = 8L * 1024 * 1024;
    private static final String PROOF_FOLDER = "payment-proofs";
    private static final String QR_FOLDER = "payment-qr";

    private final ObjectStorageService storage;
    private final String uploadDir;

    public PaymentFiles(ObjectStorageService storage, @Value("${app.upload.dir:uploads}") String uploadDir) {
        this.storage = storage;
        this.uploadDir = uploadDir;
    }

    public record Stored(String key, String contentType) {}

    public record Loaded(byte[] bytes, String contentType) {}

    /** Checks the upload is a real image of a sensible size and returns its bytes. */
    static byte[] imageBytes(MultipartFile file, String what) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Add " + what + ".");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new IllegalArgumentException("The image must be 8 MB or smaller.");
        }
        try {
            byte[] bytes = file.getBytes();
            String type = file.getContentType() == null ? "" : file.getContentType();
            if (!ImageUploadValidator.isAllowed(type) || !ImageUploadValidator.hasImageSignature(bytes)) {
                throw new IllegalArgumentException("Upload a JPG, PNG or WebP image of " + what + ".");
            }
            return bytes;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Payment screenshots never get a public address. */
    public Stored storeProof(Long bookingId, MultipartFile file) {
        return storeProof("booking-" + bookingId, file);
    }

    /** A plan payment screenshot (business → Duemet). Private like booking proofs. */
    public Stored storePlanProof(Long invoiceId, MultipartFile file) {
        return storeProof("plan-" + invoiceId, file);
    }

    private Stored storeProof(String prefix, MultipartFile file) {
        byte[] bytes = imageBytes(file, "a screenshot of your payment");
        String type = file.getContentType();
        String ext = ImageUploadValidator.extensionFor(type);
        if (storage.hasPrivateBucket()) {
            var o = storage.uploadPrivate(PROOF_FOLDER, prefix, type, bytes, ext);
            return new Stored("r2|" + o.storageKey() + "|" + o.publicUrl(), type);
        }
        String name = prefix + "-" + UUID.randomUUID() + ext;
        write(PROOF_FOLDER, name, bytes);
        return new Stored("local|" + name, type);
    }

    public Loaded loadProof(String key, String contentType) {
        if (key == null || key.isBlank()) {
            throw new NoSuchElementException("This payment has no screenshot.");
        }
        String type = contentType == null ? "image/jpeg" : contentType;
        if (key.startsWith("r2|")) {
            String[] parts = key.split("\\|", 3);
            return new Loaded(storage.download(parts[1], parts.length > 2 ? parts[2] : null), type);
        }
        String name = key.startsWith("local|") ? key.substring(6) : key;
        Path dir = dir(PROOF_FOLDER);
        Path f = dir.resolve(name).normalize();
        if (!f.startsWith(dir) || !Files.exists(f)) {
            throw new NoSuchElementException("The screenshot file is missing.");
        }
        try {
            return new Loaded(Files.readAllBytes(f), type);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A business's own payment QR, shown to customers on their booking. */
    public String storeQr(Long businessId, MultipartFile file) {
        byte[] bytes = imageBytes(file, "the QR code");
        String type = file.getContentType();
        String ext = ImageUploadValidator.extensionFor(type);
        if (storage.isConfigured()) {
            return storage.upload(QR_FOLDER, "biz-" + businessId, type, bytes, ext).publicUrl();
        }
        String name = "biz-" + businessId + "-" + UUID.randomUUID() + ext;
        write(QR_FOLDER, name, bytes);
        return "/uploads/" + QR_FOLDER + "/" + name;
    }

    /** Duemet's own payment QR, shown to businesses paying for a plan (public on purpose). */
    public String storePayeeQr(MultipartFile file) {
        byte[] bytes = imageBytes(file, "the QR code");
        String type = file.getContentType();
        String ext = ImageUploadValidator.extensionFor(type);
        if (storage.isConfigured()) {
            return storage.upload(QR_FOLDER, "duemet", type, bytes, ext).publicUrl();
        }
        String name = "duemet-" + UUID.randomUUID() + ext;
        write(QR_FOLDER, name, bytes);
        return "/uploads/" + QR_FOLDER + "/" + name;
    }

    private Path dir(String folder) {
        return Paths.get(uploadDir).toAbsolutePath().normalize().resolve(folder);
    }

    private void write(String folder, String name, byte[] bytes) {
        try {
            Path d = dir(folder);
            Files.createDirectories(d);
            Files.write(d.resolve(name), bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
