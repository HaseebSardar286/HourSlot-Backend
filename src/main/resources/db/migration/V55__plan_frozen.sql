-- Items beyond a smaller plan's limit are frozen (not bookable, hidden publicly), never deleted.
-- plan_frozen marks a freeze made by the plan, so it is never confused with the owner's own pause.
-- Service areas use status 'PLAN_FROZEN' instead (search already only matches status 'ACTIVE').
ALTER TABLE branches ADD COLUMN IF NOT EXISTS plan_frozen BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE staff ADD COLUMN IF NOT EXISTS plan_frozen BOOLEAN NOT NULL DEFAULT FALSE;
