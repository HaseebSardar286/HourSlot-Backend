-- The account the business paid Duemet from, entered in the pay-by-bank/wallet window.
ALTER TABLE subscription_invoices
    ADD COLUMN IF NOT EXISTS payer_name     VARCHAR(120),
    ADD COLUMN IF NOT EXISTS payer_account  VARCHAR(64);
