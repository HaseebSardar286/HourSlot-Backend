-- Plan payments by bank/wallet need a screenshot of the transfer (private: only the owner and super admins see it).
ALTER TABLE subscription_invoices ADD COLUMN IF NOT EXISTS proof_key  VARCHAR(400);
ALTER TABLE subscription_invoices ADD COLUMN IF NOT EXISTS proof_type VARCHAR(64);
