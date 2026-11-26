-- Refunds for direct payments: when a paid booking is cancelled, the business owes the customer money back
-- (minus any late-cancellation fee). The business sends it itself and marks it refunded on its Payments page.
ALTER TABLE bookings ADD COLUMN refund_due_amount NUMERIC(12,2);
ALTER TABLE bookings ADD COLUMN refund_due_at TIMESTAMPTZ;
ALTER TABLE bookings ADD COLUMN refunded_at TIMESTAMPTZ;
ALTER TABLE bookings ADD COLUMN refund_reference VARCHAR(120);
CREATE INDEX idx_bookings_refund_due ON bookings (business_id) WHERE refund_due_amount > 0 AND refunded_at IS NULL;

-- Booking requests waiting for the business: when it was last reminded to confirm.
ALTER TABLE bookings ADD COLUMN confirm_nudged_at TIMESTAMPTZ;
