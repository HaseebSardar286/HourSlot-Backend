package com.duemet.media.services;

import java.util.Locale;
import java.util.Set;

/**
 * Shared allowlist for gallery / profile image uploads.
 * Rejects SVG and other scriptable "image" types that browsers may execute.
 */
public final class ImageUploadValidator {

    private static final Set<String> ALLOWED = Set.of(
            "image/jpeg",
            "image/jpg",
            "image/png",
            "image/webp"
    );

    private ImageUploadValidator() {
    }

    public static boolean isAllowed(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        String normalized = contentType.trim().toLowerCase(Locale.ROOT);
        int semi = normalized.indexOf(';');
        if (semi > 0) {
            normalized = normalized.substring(0, semi).trim();
        }
        return ALLOWED.contains(normalized);
    }

    /** Verify the bytes really are JPEG/PNG/WebP; the client-supplied Content-Type is not trusted. */
    public static boolean hasImageSignature(byte[] b) {
        if (b == null || b.length < 12) {
            return false;
        }
        boolean jpeg = (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF;
        boolean png = (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G';
        boolean webp = b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P';
        return jpeg || png || webp;
    }

    public static String extensionFor(String contentType) {
        if (contentType == null) {
            return ".jpg";
        }
        String normalized = contentType.toLowerCase(Locale.ROOT);
        if (normalized.contains("png")) {
            return ".png";
        }
        if (normalized.contains("webp")) {
            return ".webp";
        }
        return ".jpg";
    }

    public static String rejectionMessage() {
        return "Only JPEG, PNG, or WebP images are allowed.";
    }
}
