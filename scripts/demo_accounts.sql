-- DEMO LOGINS for design work (run after demo_seed.sql). Emails use the reserved .example domain.
--   Owner of Fade Lab Barbers:  owner@duemet-demo.example     / DemoPass#2026
--   Customer:                   customer@duemet-demo.example  / DemoPass#2026
--   Solo provider (Ayesha Malik Makeup, slug demo-ayesha-makeup):
--                               solo@duemet-demo.example      / DemoPass#2026
--     Created on the local DB through the real API (/api/provider/individual, profile, services,
--     service area, availability, publish); only the admin approval was set directly.
--   Super admin (platform role SUPER_ADMIN, local DB only):
--                               admin@duemet-demo.example     / DemoPass#2026
-- Removed by scripts/demo_wipe.sql.

BEGIN;

DO $$
DECLARE
  v_hash TEXT := '$2a$10$sAdi3MmQHGOu1HPewfQ5g.5dOi.BjzOkoEQfWkXD1c6XeP5CsJw/y';
  v_org BIGINT;
  v_owner BIGINT;
BEGIN
  IF EXISTS (SELECT 1 FROM users WHERE email LIKE '%@duemet-demo.example') THEN
    RAISE NOTICE 'Demo accounts already exist.';
    RETURN;
  END IF;

  SELECT id INTO v_org FROM organizations WHERE slug = 'demo-fade-lab';
  IF v_org IS NULL THEN
    RAISE EXCEPTION 'Run demo_seed.sql first.';
  END IF;

  INSERT INTO users (email, password_hash, first_name, last_name, status, provider_intent, email_verified_at, created_at, updated_at)
  VALUES ('owner@duemet-demo.example', v_hash, 'Hamza', 'Qureshi', 'ACTIVE', 'BUSINESS', NOW(), NOW(), NOW())
  RETURNING id INTO v_owner;

  INSERT INTO organization_members (organization_id, user_id, status, joined_at, created_at, updated_at)
  VALUES (v_org, v_owner, 'ACTIVE', NOW(), NOW(), NOW());

  INSERT INTO member_roles (user_id, role_id, organization_id, granted_at)
  VALUES (v_owner, (SELECT id FROM roles WHERE code = 'ORG_OWNER'), v_org, NOW());

  INSERT INTO users (email, password_hash, first_name, last_name, status, email_verified_at, created_at, updated_at)
  VALUES ('customer@duemet-demo.example', v_hash, 'Sara', 'Ahmed', 'ACTIVE', NOW(), NOW(), NOW());
END $$;

COMMIT;
