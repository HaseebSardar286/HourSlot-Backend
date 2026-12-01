-- Optional link from a Duemet business to its Google Maps place, so the map shows one pin
-- (the bookable Duemet one) instead of a duplicate Google pin. Only the place ID is stored;
-- Google's own data (ratings, reviews) is fetched live and never saved.
ALTER TABLE businesses ADD COLUMN IF NOT EXISTS google_place_id VARCHAR(255);
CREATE INDEX IF NOT EXISTS idx_businesses_google_place_id ON businesses (google_place_id) WHERE google_place_id IS NOT NULL;
