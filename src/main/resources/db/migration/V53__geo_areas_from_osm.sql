-- Areas (neighbourhoods) now come from OpenStreetMap: searched worldwide and saved the first time someone picks
-- one, so every business choosing "DHA Phase 6" shares the same area. Admins can still add, edit, hide and merge.
ALTER TABLE geo_areas ADD COLUMN IF NOT EXISTS source         VARCHAR(16)  NOT NULL DEFAULT 'ADMIN';
ALTER TABLE geo_areas ADD COLUMN IF NOT EXISTS osm_key        VARCHAR(40);
ALTER TABLE geo_areas ADD COLUMN IF NOT EXISTS display_name   VARCHAR(300);
ALTER TABLE geo_areas ADD COLUMN IF NOT EXISTS merged_into_id BIGINT REFERENCES geo_areas(id);

-- One row per OpenStreetMap place (N123 / W456 / R789).
CREATE UNIQUE INDEX IF NOT EXISTS uq_geo_areas_osm_key ON geo_areas (osm_key) WHERE osm_key IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_geo_areas_search ON geo_areas (lower(name), lower(city)) WHERE deleted_at IS NULL;
