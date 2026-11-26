-- Bank/wallet plan payments switch the plan on as soon as the owner reports paying ("provisional"), and a
-- super admin verifies later. Rejection, void or no check within the window puts the previous plan back.
ALTER TABLE subscription_invoices
    ADD COLUMN IF NOT EXISTS provisional_state  VARCHAR(16),   -- ACTIVE, CONFIRMED, REVERTED
    ADD COLUMN IF NOT EXISTS provisional_start  DATE,
    ADD COLUMN IF NOT EXISTS provisional_until  DATE,
    ADD COLUMN IF NOT EXISTS prev_plan_id       BIGINT REFERENCES subscription_plans(id),
    ADD COLUMN IF NOT EXISTS prev_period_start  TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS prev_period_end    TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS rejected_at        TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_sub_invoices_provisional
    ON subscription_invoices (provisional_until) WHERE provisional_state = 'ACTIVE';
