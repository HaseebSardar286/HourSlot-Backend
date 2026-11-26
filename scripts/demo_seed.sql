-- DEMO DATA for design work. Every row it creates is tagged by a slug starting with 'demo-'.
-- Remove it all with scripts/demo_wipe.sql. Touches no existing rows.
--
--   psql "<connection>" -f scripts/demo_seed.sql
--
-- Six approved, published businesses in Karachi districts, each with one branch (map pin),
-- opening hours Mon-Sat, 3-4 services, a category and gallery photos served by the frontend
-- from /landing/*.jpg (stand-in photographs).

BEGIN;

DO $$
DECLARE
  d RECORD;
  s RECORD;
  v_org BIGINT;
  v_biz BIGINT;
  v_branch BIGINT;
  v_media BIGINT;
  v_day INT;
  v_photo TEXT;
  v_i INT;
BEGIN
  IF EXISTS (SELECT 1 FROM businesses WHERE slug LIKE 'demo-%') THEN
    RAISE NOTICE 'Demo data already present; run demo_wipe.sql first to reseed.';
    RETURN;
  END IF;

  FOR d IN
    SELECT * FROM (VALUES
      ('demo-fade-lab',       'Fade Lab Barbers',      47, 'Classic cuts, skin fades and hot-towel shaves. Walk-ins welcome, bookings first.', 'Khayaban-e-Ittehad', 'DHA Phase 6',     24.7990, 67.0640, 4.8, 126, ARRAY['barber','salon-chairs']),
      ('demo-clifton-skin',   'Clifton Skin Studio',   47, 'Facials, peels and skin consultations by licensed aestheticians.',                'Block 5',            'Clifton',         24.8138, 67.0300, 4.7,  88, ARRAY['facial','spa']),
      ('demo-smile-dental',   'Smile Dental Care',     45, 'General and cosmetic dentistry, check-ups and whitening.',                        'Shahrah-e-Faisal',   'PECHS',           24.8710, 67.0640, 4.9, 203, ARRAY['dentist','clinic']),
      ('demo-still-water',    'Still Water Spa',       47, 'Massage and body treatments in quiet private rooms.',                            'Tipu Sultan Road',   'Bahadurabad',     24.8820, 67.0720, 4.6,  61, ARRAY['massage','spa']),
      ('demo-ironworks',      'Ironworks Fitness',     49, 'Personal training, strength coaching and small-group classes.',                  'University Road',    'Gulshan-e-Iqbal', 24.9180, 67.0970, 4.5,  74, ARRAY['gym','yoga']),
      ('demo-brightway-home', 'Brightway Home Care',   52, 'Deep cleaning, move-out cleans and regular home upkeep.',                        'Shahrah-e-Jahangir', 'North Nazimabad', 24.9420, 67.0350, 4.4,  39, ARRAY['cleaning'])
    ) AS t(slug, name, cat_id, descr, street, district, lat, lon, rating, rating_count, photos)
  LOOP
    INSERT INTO organizations (name, slug, status, default_currency, country_code, timezone, city, listing_mode, created_at, updated_at)
    VALUES (d.name, d.slug, 'ACTIVE', 'PKR', 'PK', 'Asia/Karachi', 'Karachi', 'BUSINESS', NOW(), NOW())
    RETURNING id INTO v_org;

    INSERT INTO businesses (
      name, slug, description, status, is_verified, publish_status, listing_mode, provider_type,
      service_mode, onboarding_state, ops_status, organization_id, primary_category_id,
      rating_avg, rating_count, timezone, created_at, updated_at)
    VALUES (
      d.name, d.slug, d.descr, 'APPROVED', TRUE, 'PUBLISHED', 'BUSINESS', 'BUSINESS',
      CASE WHEN d.cat_id = 52 THEN 'AT_CUSTOMER' ELSE 'AT_PROVIDER' END,
      'PROFILE_COMPLETE', 'AVAILABLE', v_org, d.cat_id,
      d.rating, d.rating_count, 'Asia/Karachi', NOW(), NOW())
    RETURNING id INTO v_biz;

    INSERT INTO business_categories (business_id, category_id) VALUES (v_biz, d.cat_id);

    INSERT INTO branches (name, address, business_id, latitude, longitude, timezone, is_active, sort_order,
                          country_code, region, city, is_implicit, created_at, updated_at)
    VALUES (d.district, d.street || ', ' || d.district, v_biz, d.lat, d.lon, 'Asia/Karachi', TRUE, 0,
            'PK', 'Sindh', 'Karachi', FALSE, NOW(), NOW())
    RETURNING id INTO v_branch;

    FOR v_day IN 1..7 LOOP
      INSERT INTO branch_working_hours (branch_id, day_of_week, start_time, end_time, closed, slot_step_minutes)
      VALUES (v_branch, v_day, TIME '10:00', TIME '20:00', v_day = 7, 15);
    END LOOP;

    v_i := 0;
    FOREACH v_photo IN ARRAY d.photos LOOP
      INSERT INTO media_assets (owner_type, owner_id, storage_key, url, mime_type, sort_order)
      VALUES ('BUSINESS', v_biz, 'demo/' || v_photo || '.jpg', '/landing/' || v_photo || '.jpg', 'image/jpeg', v_i)
      RETURNING id INTO v_media;
      INSERT INTO business_media (business_id, media_asset_id, role) VALUES (v_biz, v_media, 'gallery');
      v_i := v_i + 1;
    END LOOP;

    FOR s IN
      SELECT * FROM (VALUES
        ('demo-fade-lab', 'Haircut', 'Wash, cut and style.', 45, 1500),
        ('demo-fade-lab', 'Skin fade', 'Clipper fade with a scissor finish on top.', 45, 1800),
        ('demo-fade-lab', 'Beard trim & hot towel', 'Shape-up, hot towel and oil.', 30, 900),
        ('demo-fade-lab', 'Cut & beard combo', 'Haircut plus a full beard trim.', 75, 2400),
        ('demo-clifton-skin', 'Hydrating facial', 'Cleanse, exfoliation, mask and massage.', 60, 4500),
        ('demo-clifton-skin', 'Chemical peel', 'Light peel for tone and texture.', 45, 6500),
        ('demo-clifton-skin', 'Skin consultation', 'Assessment and a treatment plan.', 30, 2000),
        ('demo-smile-dental', 'Dental check-up', 'Exam, X-ray review and advice.', 30, 3000),
        ('demo-smile-dental', 'Scaling & polishing', 'Professional cleaning.', 45, 5000),
        ('demo-smile-dental', 'Teeth whitening', 'In-chair whitening session.', 90, 18000),
        ('demo-still-water', 'Swedish massage', 'Full-body relaxation massage.', 60, 5500),
        ('demo-still-water', 'Deep tissue massage', 'Firm pressure for muscle tension.', 60, 6500),
        ('demo-still-water', 'Hot stone massage', 'Massage with heated basalt stones.', 90, 8500),
        ('demo-ironworks', 'Personal training session', 'One-to-one coached workout.', 60, 3500),
        ('demo-ironworks', 'Strength assessment', 'Movement screen and starting plan.', 45, 2500),
        ('demo-ironworks', 'Small-group class', 'Coached class of up to six people.', 60, 1500),
        ('demo-brightway-home', 'Standard home clean', 'Up to three rooms, kitchen and bathrooms.', 180, 6000),
        ('demo-brightway-home', 'Deep clean', 'Inside cupboards, appliances and fixtures.', 300, 12000),
        ('demo-brightway-home', 'Move-out clean', 'Full clean of an empty home.', 360, 15000)
      ) AS x(biz_slug, name, descr, mins, price)
      WHERE x.biz_slug = d.slug
    LOOP
      INSERT INTO services (name, description, duration_minutes, base_price, business_id, is_active, buffer_minutes,
                            capacity, is_group_service, max_concurrent, currency, sort_order, created_at, updated_at,
                            service_mode, pricing_type, allows_home_service)
      VALUES (s.name, s.descr, s.mins, s.price, v_biz, TRUE, 0, 1, FALSE, 1, 'PKR', 0, NOW(), NOW(),
              CASE WHEN d.cat_id = 52 THEN 'AT_CUSTOMER' ELSE 'AT_PROVIDER' END, 'FIXED', d.cat_id = 52);
    END LOOP;
  END LOOP;
END $$;

COMMIT;
