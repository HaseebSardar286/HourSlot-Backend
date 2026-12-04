-- Removes the four admin-seeded test businesses (slug 'duemet-test-%') and their owner logins
-- (owner-*@duemet-test.example), with everything created under them. Touches nothing else.
--   psql "<connection>" -f scripts/test_businesses_wipe.sql
BEGIN;
CREATE TEMP TABLE t_biz ON COMMIT DROP AS SELECT id, organization_id FROM businesses WHERE slug LIKE 'duemet-test-%';
CREATE TEMP TABLE t_br ON COMMIT DROP AS SELECT id FROM branches WHERE business_id IN (SELECT id FROM t_biz);
CREATE TEMP TABLE t_usr ON COMMIT DROP AS SELECT id FROM users WHERE email LIKE '%@duemet-test.example';
CREATE TEMP TABLE t_bk ON COMMIT DROP AS SELECT id FROM bookings WHERE branch_id IN (SELECT id FROM t_br);

DELETE FROM booking_status_history WHERE booking_id IN (SELECT id FROM t_bk);
DELETE FROM booking_items WHERE booking_id IN (SELECT id FROM t_bk);
DELETE FROM bookings WHERE id IN (SELECT id FROM t_bk);
DELETE FROM staff_services WHERE staff_id IN (SELECT id FROM staff WHERE branch_id IN (SELECT id FROM t_br));
DELETE FROM staff_invites WHERE business_id IN (SELECT id FROM t_biz);
DELETE FROM member_roles WHERE user_id IN (SELECT id FROM t_usr) OR organization_id IN (SELECT organization_id FROM t_biz);
DELETE FROM staff WHERE branch_id IN (SELECT id FROM t_br);
DELETE FROM branch_working_hours WHERE branch_id IN (SELECT id FROM t_br);
DELETE FROM branches WHERE id IN (SELECT id FROM t_br);
DELETE FROM services WHERE business_id IN (SELECT id FROM t_biz);
DELETE FROM business_media WHERE business_id IN (SELECT id FROM t_biz);
DELETE FROM media_assets WHERE owner_type = 'BUSINESS' AND owner_id IN (SELECT id FROM t_biz);
DELETE FROM business_categories WHERE business_id IN (SELECT id FROM t_biz);
DELETE FROM plan_alerts_sent WHERE organization_id IN (SELECT organization_id FROM t_biz);
DELETE FROM subscription_invoices WHERE organization_id IN (SELECT organization_id FROM t_biz);
DELETE FROM organization_subscriptions WHERE organization_id IN (SELECT organization_id FROM t_biz);
DELETE FROM businesses WHERE id IN (SELECT id FROM t_biz);
DELETE FROM organization_members WHERE organization_id IN (SELECT organization_id FROM t_biz) OR user_id IN (SELECT id FROM t_usr);
DELETE FROM organizations WHERE id IN (SELECT organization_id FROM t_biz);
DELETE FROM notifications WHERE user_id IN (SELECT id FROM t_usr);
DELETE FROM notification_preferences WHERE user_id IN (SELECT id FROM t_usr);
DELETE FROM auth_refresh_tokens WHERE user_id IN (SELECT id FROM t_usr);
UPDATE audit_events SET actor_user_id = NULL WHERE actor_user_id IN (SELECT id FROM t_usr);
DELETE FROM users WHERE id IN (SELECT id FROM t_usr);
COMMIT;
