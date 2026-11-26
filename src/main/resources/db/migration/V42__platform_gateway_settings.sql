-- Duemet's own payment gateway account (Safepay), entered by a super admin instead of server env vars.
-- Secret values are stored AES-GCM encrypted by the application; env vars remain the fallback.
CREATE TABLE IF NOT EXISTS platform_settings (
    setting_key         VARCHAR(64)  PRIMARY KEY,
    value               TEXT,
    encrypted           BOOLEAN      NOT NULL DEFAULT FALSE,
    updated_by_user_id  BIGINT       REFERENCES users(id),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT now()
);
