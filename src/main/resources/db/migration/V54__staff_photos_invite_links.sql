-- Staff photos, and invites that link a login to an existing staff record (no duplicate staff).
ALTER TABLE staff ADD COLUMN IF NOT EXISTS photo_url VARCHAR(600);
ALTER TABLE staff_invites ADD COLUMN IF NOT EXISTS staff_id BIGINT REFERENCES staff(id);
CREATE INDEX IF NOT EXISTS idx_staff_invites_staff ON staff_invites (staff_id) WHERE staff_id IS NOT NULL;
