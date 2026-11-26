-- An invoice exists only once a plan payment is confirmed and the plan is active (new or renewal).
-- Until then the row is a payment request: it carries a request number and no invoice number.
CREATE SEQUENCE IF NOT EXISTS payment_request_seq START 1001;

ALTER TABLE subscription_invoices ALTER COLUMN invoice_number DROP NOT NULL;
ALTER TABLE subscription_invoices ADD COLUMN IF NOT EXISTS request_number VARCHAR(32) UNIQUE;

-- Existing unpaid rows become payment requests.
UPDATE subscription_invoices
   SET request_number = replace(invoice_number, 'INV-', 'REQ-'), invoice_number = NULL
 WHERE status <> 'PAID';
