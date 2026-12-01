-- Google Maps was dropped in favour of free OpenStreetMap data, so the Google place link from V44 is unused.
DROP INDEX IF EXISTS idx_businesses_google_place_id;
ALTER TABLE businesses DROP COLUMN IF EXISTS google_place_id;
