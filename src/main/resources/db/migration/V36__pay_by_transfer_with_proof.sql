-- Pay by bank or wallet transfer when booking: the customer pays the business directly, uploads a screenshot
-- of the payment, and the business confirms it. Only then is the booking confirmed. Duemet never holds money.

-- Per-business rules for taking payment at booking time.
CREATE TABLE business_payment_settings (
    business_id         BIGINT      PRIMARY KEY REFERENCES businesses(id),
    transfer_mode       VARCHAR(16) NOT NULL DEFAULT 'OPTIONAL',   -- OFF, OPTIONAL (customer chooses), REQUIRED
    pay_window_minutes  INT         NOT NULL DEFAULT 60 CHECK (pay_window_minutes BETWEEN 15 AND 1440),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (transfer_mode IN ('OFF', 'OPTIONAL', 'REQUIRED'))
);

-- A business can show its own official QR (e.g. a Raast or wallet merchant QR) for each method.
ALTER TABLE business_payment_methods ADD COLUMN qr_image_url TEXT;
ALTER TABLE business_payment_methods ADD COLUMN iban VARCHAR(34);

-- The screenshot the customer uploaded with a payment. Private: served only through authorised endpoints.
ALTER TABLE booking_payment_records ADD COLUMN proof_key TEXT;
ALTER TABLE booking_payment_records ADD COLUMN proof_content_type VARCHAR(64);

-- Until when an unpaid transfer booking holds its slot.
ALTER TABLE bookings ADD COLUMN payment_due_at TIMESTAMPTZ;
CREATE INDEX idx_bookings_payment_due ON bookings (payment_due_at)
    WHERE payment_due_at IS NOT NULL AND status = 'PENDING';
