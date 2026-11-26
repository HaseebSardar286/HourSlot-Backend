package com.duemet.organization.services;

import com.duemet.media.services.ObjectStorageService;
import com.duemet.shared.jdbc.JdbcSupport;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One-off: copies verification documents that were stored in the public bucket into the private
 * bucket, repoints their media rows, then deletes the public copy. Safe to run more than once
 * (rows already carrying the private marker are skipped).
 */
@Service
public class VerificationStorageMigration {
    private static final Logger log = LogManager.getLogger(VerificationStorageMigration.class);

    private final ObjectStorageService storage;
    private final JdbcSupport jdbc;

    public VerificationStorageMigration(ObjectStorageService storage, JdbcSupport jdbc) {
        this.storage = storage;
        this.jdbc = jdbc;
    }

    public Map<String, Object> run() {
        if (!storage.hasPrivateBucket()) {
            throw new IllegalStateException("Set R2_PRIVATE_BUCKET_NAME and restart before migrating.");
        }
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT DISTINCT m.id, m.storage_key, m.url, m.mime_type
                  FROM business_verification_documents d
                  JOIN media_assets m ON m.id = d.media_asset_id
                 WHERE m.storage_key IS NOT NULL
                   AND (m.url IS NULL OR m.url NOT LIKE :marker)
                """, jdbc.params().addValue("marker", ObjectStorageService.PRIVATE_URL_PREFIX + "%"));
        int moved = 0;
        int failed = 0;
        for (Map<String, Object> row : rows) {
            Long id = ((Number) row.get("id")).longValue();
            String key = (String) row.get("storage_key");
            String url = (String) row.get("url");
            try {
                byte[] bytes = storage.download(key, url);
                int dot = key.lastIndexOf('.');
                String ext = dot > 0 ? key.substring(dot) : "";
                ObjectStorageService.StoredObject stored = storage.uploadPrivate(
                        storage.verificationFolder(), "doc", (String) row.get("mime_type"), bytes, ext);
                jdbc.jdbc().update("UPDATE media_assets SET storage_key = :k, url = :u WHERE id = :id",
                        jdbc.params().addValue("k", stored.storageKey()).addValue("u", stored.publicUrl()).addValue("id", id));
                storage.delete(key, url);
                moved++;
            } catch (RuntimeException e) {
                failed++;
                log.warn("Could not move verification media {} to the private bucket: {}", id, e.getMessage());
            }
        }
        log.info("Verification storage migration: {} moved, {} failed", moved, failed);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", rows.size());
        out.put("moved", moved);
        out.put("failed", failed);
        return out;
    }
}
