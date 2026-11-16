-- Seed Super Admin (idempotent). NO credentials live in this file.
--
-- Usage (generate a BCrypt hash of a NEW strong password first, e.g. with `htpasswd -bnBC 10 "" 'pw' | tr -d ':\n'`
-- or any bcrypt tool; never commit the plaintext or the hash):
--
--   psql "$DATABASE_URL" \
--     -v admin_email='you@example.com' \
--     -v admin_hash='$2b$10$...' \
--     -v admin_first='First' -v admin_last='Last' \
--     -f scripts/seed_super_admin.sql

\if :{?admin_email}
\else
  \echo 'ERROR: pass -v admin_email=... -v admin_hash=... (see header)'
  \quit 1
\endif

INSERT INTO users (
    email, password_hash, first_name, last_name, status,
    email_verified_at, created_at, provider_intent
)
SELECT
    :'admin_email',
    :'admin_hash',
    COALESCE(NULLIF(:'admin_first', ''), 'Admin'),
    COALESCE(NULLIF(:'admin_last', ''), 'User'),
    'ACTIVE',
    NOW(),
    NOW(),
    NULL
WHERE NOT EXISTS (
    SELECT 1 FROM users
    WHERE email = :'admin_email' AND deleted_at IS NULL
);

UPDATE users
SET password_hash = :'admin_hash',
    status = 'ACTIVE',
    email_verified_at = COALESCE(email_verified_at, NOW()),
    updated_at = NOW(),
    deleted_at = NULL
WHERE email = :'admin_email';

INSERT INTO member_roles (user_id, role_id, granted_at)
SELECT u.id, r.id, NOW()
FROM users u
JOIN roles r ON r.code = 'SUPER_ADMIN' AND r.is_system = TRUE
WHERE u.email = :'admin_email'
  AND u.deleted_at IS NULL
  AND NOT EXISTS (
      SELECT 1 FROM member_roles mr
      WHERE mr.user_id = u.id AND mr.role_id = r.id AND mr.deleted_at IS NULL
  );
