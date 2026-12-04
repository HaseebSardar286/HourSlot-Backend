package com.duemet.billing;

import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Duemet's payment gateway account, entered by a super admin. Secrets are encrypted at rest (AES-256-GCM)
 * and never sent back to the browser; server env vars are the fallback when a value has not been saved.
 */
@Service
public class GatewaySettingsService {
    public static final String ENVIRONMENT = "safepay.environment";
    public static final String SECRET_KEY = "safepay.secret-key";
    public static final String WEBHOOK_SECRET = "safepay.webhook-secret";
    private static final List<String> SECRETS = List.of(SECRET_KEY, WEBHOOK_SECRET);

    private final JdbcSupport jdbc;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();
    /** Decrypted values; cleared on every save. Missing key = not saved in the database. */
    private final Map<String, String> cache = new ConcurrentHashMap<>();
    private volatile boolean loaded;
    private final List<Runnable> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    public GatewaySettingsService(JdbcSupport jdbc,
                                  @Value("${app.settings.encryption-key:}") String encryptionKey,
                                  @Value("${app.security.jwt.secret:}") String jwtSecret) {
        this.jdbc = jdbc;
        String material = encryptionKey != null && !encryptionKey.isBlank() ? encryptionKey : jwtSecret;
        if (material == null || material.isBlank()) {
            throw new IllegalStateException("Set APP_SETTINGS_KEY (or JWT_SECRET) so gateway secrets can be encrypted.");
        }
        try {
            this.key = new SecretKeySpec(MessageDigest.getInstance("SHA-256")
                    .digest(("duemet-settings:" + material).getBytes(StandardCharsets.UTF_8)), "AES");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Runs after settings change (e.g. to drop a cached gateway token). */
    public void onChange(Runnable r) {
        listeners.add(r);
    }

    /** The saved value, or null when the admin has not saved one. */
    public String get(String settingKey) {
        if (!loaded) {
            reload();
        }
        return cache.get(settingKey);
    }

    private synchronized void reload() {
        cache.clear();
        for (Map<String, Object> row : jdbc.jdbc().queryForList(
                "SELECT setting_key, value, encrypted FROM platform_settings", jdbc.params())) {
            Object v = row.get("value");
            if (v == null) {
                continue;
            }
            String s = String.valueOf(v);
            String plain = Boolean.TRUE.equals(row.get("encrypted")) ? decrypt(s) : s;
            if (plain != null) {
                cache.put(String.valueOf(row.get("setting_key")), plain);
            }
        }
        loaded = true;
    }

    /** Safe view for the admin page: secrets only as "saved" plus their last 4 characters. */
    public Map<String, Object> adminView(boolean envSecretKey, boolean envWebhookSecret, String envEnvironment) {
        Map<String, Object> m = new LinkedHashMap<>();
        String environment = get(ENVIRONMENT);
        m.put("environment", environment != null ? environment : envEnvironment);
        m.put("secretKey", secretView(get(SECRET_KEY), envSecretKey));
        m.put("webhookSecret", secretView(get(WEBHOOK_SECRET), envWebhookSecret));
        m.put("plans", BillingSupport.camel(jdbc.jdbc().queryForList("""
                SELECT code, name, price, currency, safepay_plan_id FROM subscription_plans
                 WHERE is_active = TRUE AND price > 0 ORDER BY sort_order
                """, jdbc.params())));
        return m;
    }

    private static Map<String, Object> secretView(String saved, boolean inEnv) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("saved", saved != null);
        m.put("last4", saved != null && saved.length() >= 4 ? saved.substring(saved.length() - 4) : null);
        m.put("fromServerConfig", saved == null && inEnv);
        return m;
    }

    /**
     * Saves what the admin changed. A secret left empty keeps its current value; {@code clear*} removes it.
     */
    @Transactional
    public void save(Map<String, Object> body, Long adminUserId) {
        String environment = str(body.get("environment"));
        if (environment != null) {
            environment = environment.toLowerCase(Locale.ROOT);
            if (!environment.equals("sandbox") && !environment.equals("production")) {
                throw new IllegalArgumentException("Environment must be sandbox or production.");
            }
            put(ENVIRONMENT, environment, adminUserId);
        }
        saveSecret(SECRET_KEY, body.get("secretKey"), Boolean.TRUE.equals(body.get("clearSecretKey")), adminUserId);
        saveSecret(WEBHOOK_SECRET, body.get("webhookSecret"), Boolean.TRUE.equals(body.get("clearWebhookSecret")), adminUserId);
        if (body.get("plans") instanceof Map<?, ?> plans) {
            for (Map.Entry<?, ?> e : plans.entrySet()) {
                String id = str(e.getValue());
                if (id != null && !id.matches("[A-Za-z0-9_-]{3,64}")) {
                    throw new IllegalArgumentException("Safepay plan IDs use letters, digits, - and _ only.");
                }
                jdbc.update("UPDATE subscription_plans SET safepay_plan_id = :id WHERE code = :c",
                        jdbc.params().addValue("id", id).addValue("c", String.valueOf(e.getKey()).toUpperCase(Locale.ROOT)));
            }
        }
        loaded = false;
        listeners.forEach(Runnable::run);
    }

    /** Saves a plain setting (e.g. Duemet's bank details); an empty value removes it. */
    @Transactional
    public void putPlain(String settingKey, String value, Long adminUserId) {
        if (value == null || value.isBlank()) {
            jdbc.update("DELETE FROM platform_settings WHERE setting_key = :k", jdbc.params().addValue("k", settingKey));
        } else {
            put(settingKey, value.trim(), adminUserId);
        }
        loaded = false;
        listeners.forEach(Runnable::run);
    }

    private void saveSecret(String settingKey, Object value, boolean clear, Long adminUserId) {
        if (clear) {
            jdbc.update("DELETE FROM platform_settings WHERE setting_key = :k", jdbc.params().addValue("k", settingKey));
            return;
        }
        String v = str(value);
        if (v == null) {
            return; // left empty: keep the saved secret
        }
        if (v.length() > 512) {
            throw new IllegalArgumentException("That key is too long.");
        }
        put(settingKey, v, adminUserId);
    }

    private void put(String settingKey, String value, Long adminUserId) {
        boolean secret = SECRETS.contains(settingKey);
        jdbc.update("""
                INSERT INTO platform_settings (setting_key, value, encrypted, updated_by_user_id, updated_at)
                VALUES (:k, :v, :e, :u, now())
                ON CONFLICT (setting_key) DO UPDATE SET value = EXCLUDED.value, encrypted = EXCLUDED.encrypted,
                       updated_by_user_id = EXCLUDED.updated_by_user_id, updated_at = now()
                """, jdbc.params().addValue("k", settingKey).addValue("v", secret ? encrypt(value) : value)
                .addValue("e", secret).addValue("u", adminUserId));
    }

    private String encrypt(String plain) {
        try {
            byte[] iv = new byte[12];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return "v1:" + Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array());
        } catch (Exception e) {
            throw new IllegalStateException("Could not encrypt the setting.", e);
        }
    }

    private String decrypt(String stored) {
        try {
            byte[] all = Base64.getDecoder().decode(stored.startsWith("v1:") ? stored.substring(3) : stored);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, all, 0, 12));
            return new String(c.doFinal(all, 12, all.length - 12), StandardCharsets.UTF_8);
        } catch (Exception e) {
            // Encryption key changed: treat as not saved so the admin re-enters it.
            return null;
        }
    }

    private static String str(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : s;
    }
}
