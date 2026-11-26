-- A business prices everything in its organisation's currency. Earlier code let services and packages carry
-- their own currency (a form choice, or a built-in "USD" default), which showed dollars next to rupees.

-- The platform default is PKR, not USD.
UPDATE system_settings SET value = '"PKR"'::jsonb WHERE key = 'default_currency' AND value = '"USD"'::jsonb;

-- Column defaults: PKR instead of USD.
ALTER TABLE organizations    ALTER COLUMN default_currency SET DEFAULT 'PKR';
ALTER TABLE services         ALTER COLUMN currency SET DEFAULT 'PKR';
ALTER TABLE service_packages ALTER COLUMN currency SET DEFAULT 'PKR';
ALTER TABLE bookings         ALTER COLUMN currency SET DEFAULT 'PKR';
ALTER TABLE payments         ALTER COLUMN currency SET DEFAULT 'PKR';
ALTER TABLE membership_plans ALTER COLUMN currency SET DEFAULT 'PKR';
ALTER TABLE subscription_plans ALTER COLUMN currency SET DEFAULT 'PKR';

-- Organisations without a currency get the platform default.
UPDATE organizations SET default_currency = 'PKR' WHERE default_currency IS NULL OR TRIM(default_currency) = '';

-- Services, packages and bookings follow their business's organisation.
UPDATE services s SET currency = o.default_currency, updated_at = now()
  FROM businesses b JOIN organizations o ON o.id = b.organization_id
 WHERE b.id = s.business_id AND s.currency IS DISTINCT FROM o.default_currency;

UPDATE service_packages p SET currency = o.default_currency, updated_at = now()
  FROM businesses b JOIN organizations o ON o.id = b.organization_id
 WHERE b.id = p.business_id AND p.currency IS DISTINCT FROM o.default_currency;

UPDATE bookings bk SET currency = o.default_currency
  FROM businesses b JOIN organizations o ON o.id = b.organization_id
 WHERE b.id = bk.business_id AND bk.currency IS DISTINCT FROM o.default_currency;
