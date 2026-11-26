-- DEMO ACTIVITY for Fade Lab Barbers (run after demo_seed.sql and demo_accounts.sql):
-- 3 staff with their services, 4 more demo customers (.example), and 14 bookings spread over
-- the past two weeks, today and the next week, in mixed statuses. Removed by demo_wipe.sql.

BEGIN;

DO $$
DECLARE
  v_hash TEXT := '$2a$10$sAdi3MmQHGOu1HPewfQ5g.5dOi.BjzOkoEQfWkXD1c6XeP5CsJw/y';
  v_biz BIGINT;
  v_org BIGINT;
  v_branch BIGINT;
  v_staff BIGINT[] := '{}';
  v_cust BIGINT[];
  v_id BIGINT;
  v_bk BIGINT;
  v_svc RECORD;
  b RECORD;
  v_start TIMESTAMP;
  v_i INT := 0;
BEGIN
  SELECT id, organization_id INTO v_biz, v_org FROM businesses WHERE slug = 'demo-fade-lab';
  SELECT id INTO v_branch FROM branches WHERE business_id = v_biz ORDER BY id LIMIT 1;
  IF v_branch IS NULL THEN RAISE EXCEPTION 'Run demo_seed.sql first.'; END IF;
  IF EXISTS (SELECT 1 FROM staff WHERE branch_id = v_branch) THEN
    RAISE NOTICE 'Demo activity already present.';
    RETURN;
  END IF;

  -- Staff, each offering every Fade Lab service.
  FOR b IN SELECT * FROM (VALUES
      ('Bilal Khan',   'Senior Barber', 'Skin fades, beard sculpting', 4.9, 1),
      ('Usman Tariq',  'Barber',        'Classic cuts, hot-towel shaves', 4.7, 2),
      ('Ali Raza',     'Junior Barber', 'Kids cuts, line-ups', 4.5, 3)
    ) AS t(name, title, spec, rating, ord)
  LOOP
    INSERT INTO staff (created_at, display_name, designation, specialty, branch_id, rating_avg, is_active, sort_order, is_implicit, updated_at)
    VALUES (NOW(), b.name, b.title, b.spec, v_branch, b.rating, TRUE, b.ord, FALSE, NOW())
    RETURNING id INTO v_id;
    v_staff := v_staff || v_id;
    INSERT INTO staff_services (service_id, staff_id) SELECT id, v_id FROM services WHERE business_id = v_biz;
  END LOOP;

  -- Customers: Sara from demo_accounts.sql plus four more.
  INSERT INTO users (email, password_hash, first_name, last_name, status, email_verified_at, created_at, updated_at)
  SELECT e, v_hash, f, l, 'ACTIVE', NOW(), NOW(), NOW() FROM (VALUES
    ('ayesha@duemet-demo.example', 'Ayesha', 'Malik'),
    ('omar@duemet-demo.example',   'Omar',   'Siddiqui'),
    ('fatima@duemet-demo.example', 'Fatima', 'Hussain'),
    ('danish@duemet-demo.example', 'Danish', 'Iqbal')) AS c(e, f, l)
  WHERE NOT EXISTS (SELECT 1 FROM users WHERE email = c.e);
  SELECT array_agg(id ORDER BY id) INTO v_cust FROM users WHERE email LIKE '%@duemet-demo.example' AND email <> 'owner@duemet-demo.example';

  -- Bookings: day offset from today, start hour (Karachi), service index, staff index, status, payment.
  FOR b IN SELECT * FROM (VALUES
      (-12, 11.0, 1, 1, 'COMPLETED', 'PAID'),
      (-10, 15.5, 2, 2, 'COMPLETED', 'PAID'),
      ( -8, 12.0, 4, 1, 'COMPLETED', 'PAID'),
      ( -6, 17.0, 3, 3, 'NO_SHOW',   'UNPAID'),
      ( -4, 13.0, 1, 2, 'COMPLETED', 'PAID'),
      ( -2, 16.0, 2, 1, 'CANCELLED', 'UNPAID'),
      ( -1, 11.5, 4, 2, 'COMPLETED', 'PAID'),
      (  0, 11.0, 1, 1, 'COMPLETED', 'PAID'),
      (  0, 14.0, 2, 2, 'CONFIRMED', 'UNPAID'),
      (  0, 16.5, 4, 1, 'CONFIRMED', 'UNPAID'),
      (  0, 18.0, 3, 3, 'PENDING',   'UNPAID'),
      (  1, 12.0, 2, 1, 'CONFIRMED', 'UNPAID'),
      (  3, 15.0, 1, 2, 'PENDING',   'UNPAID'),
      (  5, 17.5, 4, 3, 'CONFIRMED', 'UNPAID')
    ) AS t(day_off, hr, svc_i, staff_i, st, pay)
  LOOP
    v_i := v_i + 1;
    SELECT * INTO v_svc FROM services WHERE business_id = v_biz ORDER BY id OFFSET b.svc_i - 1 LIMIT 1;
    v_start := (date_trunc('day', NOW() AT TIME ZONE 'Asia/Karachi') + make_interval(days => b.day_off))
               + make_interval(mins => (b.hr * 60)::int);

    INSERT INTO bookings (booking_time, end_time, created_at, status, payment_status, payment_method, branch_id,
                          version, public_code, customer_user_id, organization_id, business_id, total_price,
                          currency, source, updated_at)
    VALUES (v_start, v_start + make_interval(mins => v_svc.duration_minutes), v_start - INTERVAL '2 days',
            b.st, b.pay, 'VENUE', v_branch, 0, 'DEMO' || lpad(v_i::text, 4, '0'),
            v_cust[1 + (v_i % array_length(v_cust, 1))], v_org, v_biz, v_svc.base_price, 'PKR', 'DIRECT', NOW())
    RETURNING id INTO v_bk;

    INSERT INTO booking_items (booking_id, service_id, staff_id, start_time, end_time, unit_price, price_multiplier,
                               line_total, sort_order, blocks_slot)
    VALUES (v_bk, v_svc.id, v_staff[b.staff_i], v_start AT TIME ZONE 'Asia/Karachi',
            (v_start + make_interval(mins => v_svc.duration_minutes)) AT TIME ZONE 'Asia/Karachi',
            v_svc.base_price, 1, v_svc.base_price, 0, b.st NOT IN ('CANCELLED', 'NO_SHOW'));
  END LOOP;
END $$;

COMMIT;

-- Studio plan for the demo org so its 3 staff fit the plan's seat limit.
UPDATE organization_subscriptions SET plan_id = (SELECT id FROM subscription_plans WHERE code = 'STUDIO'), updated_at = NOW()
WHERE organization_id = (SELECT id FROM organizations WHERE slug = 'demo-fade-lab');
