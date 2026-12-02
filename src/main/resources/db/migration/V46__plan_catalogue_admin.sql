-- Plans become fully admin-editable: PKR prices, yearly price, a feature catalogue, monthly booking limits,
-- complimentary (admin-granted) plans, and de-duplicated usage / renewal alerts.

-- ---------------------------------------------------------------- plans
ALTER TABLE subscription_plans ADD COLUMN IF NOT EXISTS yearly_price NUMERIC(12,2);
ALTER TABLE subscription_plans ADD COLUMN IF NOT EXISTS description  VARCHAR(300);
ALTER TABLE subscription_plans ADD COLUMN IF NOT EXISTS highlight    BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE subscription_plans SET price = 0,     yearly_price = 0,      currency = 'PKR', sort_order = 10, highlight = FALSE,
       description = 'Everything a single location needs to take bookings.' WHERE code = 'STARTER';
UPDATE subscription_plans SET price = 4500,  yearly_price = 45000,  currency = 'PKR', sort_order = 20, highlight = FALSE,
       description = 'Grow a small business: pricing tools, promotions and customer records.' WHERE code = 'STUDIO';
UPDATE subscription_plans SET price = 16500, yearly_price = 165000, currency = 'PKR', sort_order = 30, highlight = TRUE,
       description = 'Run a team: staff tools, front desk and full reports.' WHERE code = 'BUSINESS';
UPDATE subscription_plans SET price = 39500, yearly_price = 395000, currency = 'PKR', sort_order = 40, highlight = FALSE,
       description = 'Unlimited branches and staff, with priority support.' WHERE code = 'CHAIN';

-- ---------------------------------------------------------------- feature catalogue
-- kind LIMIT = a number (-1 = unlimited); FEATURE = on/off.
-- enforced = the code checks it; FALSE means it is shown on plans only (e.g. added by an admin, not built yet).
CREATE TABLE IF NOT EXISTS plan_features (
    code         VARCHAR(64)  PRIMARY KEY,
    label        VARCHAR(120) NOT NULL,
    kind         VARCHAR(16)  NOT NULL CHECK (kind IN ('LIMIT', 'FEATURE')),
    unit         VARCHAR(60),
    description  VARCHAR(300),
    sort_order   INT          NOT NULL DEFAULT 0,
    visible      BOOLEAN      NOT NULL DEFAULT TRUE,
    enforced     BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ
);

INSERT INTO plan_features (code, label, kind, unit, description, sort_order, visible, enforced) VALUES
    ('max_branches',         'Branches',                    'LIMIT',   'branches',  'Locations the business can run.', 10, TRUE, TRUE),
    ('max_staff',            'Staff',                       'LIMIT',   'staff',     'Team members with a login or calendar.', 20, TRUE, TRUE),
    ('max_service_areas',    'Home-service areas',          'LIMIT',   'areas',     'Areas covered for at-home services.', 30, TRUE, TRUE),
    ('max_bookings_monthly', 'Bookings per month',          'LIMIT',   'bookings',  'All new bookings in a calendar month (online and owner-added). Cancelled bookings do not count.', 40, TRUE, TRUE),
    ('peak_pricing',         'Peak pricing',                'FEATURE', NULL,        'Charge more at busy times.', 50, TRUE, TRUE),
    ('packages',             'Packages',                    'FEATURE', NULL,        'Sell bundles of sessions.', 60, TRUE, TRUE),
    ('promo_codes',          'Promo codes',                 'FEATURE', NULL,        'Discount codes for customers.', 70, TRUE, TRUE),
    ('customer_records',     'Customer records',            'FEATURE', NULL,        'Private notes and tags on customers.', 80, TRUE, TRUE),
    ('waitlist',             'Waitlist',                    'FEATURE', NULL,        'Customers join a waitlist for full days.', 90, TRUE, TRUE),
    ('front_desk',           'Front desk & walk-in queue',  'FEATURE', NULL,        'Check-ins, walk-ins and the live queue.', 100, TRUE, TRUE),
    ('staff_tools',          'Staff tools',                 'FEATURE', NULL,        'Rota, leave, swaps, attendance, pay, commission, targets and checklists.', 110, TRUE, TRUE),
    ('full_insights',        'Full insights & export',      'FEATURE', NULL,        'Team and customer reports, and export. The overview is on every plan.', 120, TRUE, TRUE),
    ('priority_support',     'Priority support',            'FEATURE', NULL,        'Support tickets answered first.', 130, TRUE, FALSE),
    ('home_service',         'Home services',               'FEATURE', NULL,        'Offer services at the customer''s location.', 140, FALSE, TRUE),
    -- Kept but hidden: not built yet, or replaced.
    ('max_quotes_monthly',   'Quotes per month',            'LIMIT',   'quotes',    'Replaced by bookings per month.', 900, FALSE, TRUE),
    ('max_businesses',       'Businesses',                  'LIMIT',   'businesses','Not built: one business per owner.', 910, FALSE, FALSE),
    ('sms_monthly',          'SMS reminders per month',     'LIMIT',   'SMS',       'Not built: no SMS sending yet.', 920, FALSE, FALSE),
    ('last_minute_deals',    'Last-minute deals',           'FEATURE', NULL,        'Not built yet.', 930, FALSE, FALSE),
    ('owner_reply',          'Reply to reviews',            'FEATURE', NULL,        'Not built yet.', 940, FALSE, FALSE),
    ('white_label',          'Remove Duemet branding',      'FEATURE', NULL,        'Not built yet.', 950, FALSE, FALSE),
    ('yield_dashboard',      'Yield dashboard',             'FEATURE', NULL,        'Replaced by Full insights.', 960, FALSE, FALSE)
ON CONFLICT (code) DO NOTHING;

-- ---------------------------------------------------------------- plan values
INSERT INTO plan_entitlements (plan_id, entitlement_code, value_type, value)
SELECT p.id, v.code, v.value_type, v.value
FROM subscription_plans p
JOIN (VALUES
    ('STARTER',  'max_branches', 'INT', '1'),   ('STUDIO', 'max_branches', 'INT', '2'),
    ('BUSINESS', 'max_branches', 'INT', '5'),   ('CHAIN',  'max_branches', 'INT', '-1'),
    ('STARTER',  'max_staff', 'INT', '3'),      ('STUDIO', 'max_staff', 'INT', '10'),
    ('BUSINESS', 'max_staff', 'INT', '25'),     ('CHAIN',  'max_staff', 'INT', '-1'),
    ('STARTER',  'max_service_areas', 'INT', '3'),  ('STUDIO', 'max_service_areas', 'INT', '8'),
    ('BUSINESS', 'max_service_areas', 'INT', '20'), ('CHAIN',  'max_service_areas', 'INT', '-1'),
    ('STARTER',  'max_bookings_monthly', 'INT', '100'),  ('STUDIO', 'max_bookings_monthly', 'INT', '600'),
    ('BUSINESS', 'max_bookings_monthly', 'INT', '2500'), ('CHAIN',  'max_bookings_monthly', 'INT', '-1'),
    ('STARTER',  'max_quotes_monthly', 'INT', '-1'), ('STUDIO', 'max_quotes_monthly', 'INT', '-1'),
    ('BUSINESS', 'max_quotes_monthly', 'INT', '-1'), ('CHAIN',  'max_quotes_monthly', 'INT', '-1'),

    ('STARTER',  'peak_pricing', 'BOOL', 'false'), ('STUDIO', 'peak_pricing', 'BOOL', 'true'),
    ('BUSINESS', 'peak_pricing', 'BOOL', 'true'),  ('CHAIN',  'peak_pricing', 'BOOL', 'true'),
    ('STARTER',  'packages', 'BOOL', 'false'),     ('STUDIO', 'packages', 'BOOL', 'true'),
    ('BUSINESS', 'packages', 'BOOL', 'true'),      ('CHAIN',  'packages', 'BOOL', 'true'),
    ('STARTER',  'promo_codes', 'BOOL', 'false'),  ('STUDIO', 'promo_codes', 'BOOL', 'true'),
    ('BUSINESS', 'promo_codes', 'BOOL', 'true'),   ('CHAIN',  'promo_codes', 'BOOL', 'true'),
    ('STARTER',  'customer_records', 'BOOL', 'false'), ('STUDIO', 'customer_records', 'BOOL', 'true'),
    ('BUSINESS', 'customer_records', 'BOOL', 'true'),  ('CHAIN',  'customer_records', 'BOOL', 'true'),
    ('STARTER',  'waitlist', 'BOOL', 'false'),     ('STUDIO', 'waitlist', 'BOOL', 'false'),
    ('BUSINESS', 'waitlist', 'BOOL', 'true'),      ('CHAIN',  'waitlist', 'BOOL', 'true'),
    ('STARTER',  'front_desk', 'BOOL', 'false'),   ('STUDIO', 'front_desk', 'BOOL', 'false'),
    ('BUSINESS', 'front_desk', 'BOOL', 'true'),    ('CHAIN',  'front_desk', 'BOOL', 'true'),
    ('STARTER',  'staff_tools', 'BOOL', 'false'),  ('STUDIO', 'staff_tools', 'BOOL', 'false'),
    ('BUSINESS', 'staff_tools', 'BOOL', 'true'),   ('CHAIN',  'staff_tools', 'BOOL', 'true'),
    ('STARTER',  'full_insights', 'BOOL', 'false'), ('STUDIO', 'full_insights', 'BOOL', 'false'),
    ('BUSINESS', 'full_insights', 'BOOL', 'true'),  ('CHAIN',  'full_insights', 'BOOL', 'true'),
    ('STARTER',  'priority_support', 'BOOL', 'false'), ('STUDIO', 'priority_support', 'BOOL', 'false'),
    ('BUSINESS', 'priority_support', 'BOOL', 'false'), ('CHAIN',  'priority_support', 'BOOL', 'true'),
    ('STARTER',  'home_service', 'BOOL', 'true'),  ('STUDIO', 'home_service', 'BOOL', 'true'),
    ('BUSINESS', 'home_service', 'BOOL', 'true'),  ('CHAIN',  'home_service', 'BOOL', 'true')
) AS v(plan_code, code, value_type, value) ON v.plan_code = p.code
ON CONFLICT (plan_id, entitlement_code) DO UPDATE SET value_type = EXCLUDED.value_type, value = EXCLUDED.value;

-- Old "999 = unlimited" values become -1 so the admin grid shows "Unlimited".
UPDATE plan_entitlements SET value = '-1' WHERE value_type = 'INT' AND value ~ '^[0-9]+$' AND value::int >= 999;

-- ---------------------------------------------------------------- complimentary plans
-- An admin can move a business to a plan for N days at no charge: no renewal invoice, back to Starter at the end.
ALTER TABLE organization_subscriptions ADD COLUMN IF NOT EXISTS complimentary BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE organization_subscriptions ADD COLUMN IF NOT EXISTS admin_note    VARCHAR(300);

-- ---------------------------------------------------------------- alerts sent once
-- e.g. ('max_bookings_monthly', '2026-12', '80'), ('renewal', '2026-12-31', 'D-3').
CREATE TABLE IF NOT EXISTS plan_alerts_sent (
    organization_id BIGINT      NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    alert_code      VARCHAR(64) NOT NULL,
    period_key      VARCHAR(32) NOT NULL,
    level           VARCHAR(16) NOT NULL,
    sent_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (organization_id, alert_code, period_key, level)
);

-- Monthly booking count per organisation (created_at index for the month window).
CREATE INDEX IF NOT EXISTS idx_bookings_created_at ON bookings (created_at);
