-- Which owner menus (and the pages/APIs behind them) each plan feature opens. Super admins edit this in
-- Admin → Plans & limits → Menus; nothing here is fixed in code. Rows below are only the starting values.
CREATE TABLE IF NOT EXISTS plan_menus (
    menu_key      VARCHAR(120) PRIMARY KEY,           -- the page path, e.g. /business/front-desk
    audience      VARCHAR(16)  NOT NULL CHECK (audience IN ('BUSINESS', 'PROVIDER')),
    group_label   VARCHAR(80)  NOT NULL,
    label         VARCHAR(80)  NOT NULL,
    sort_order    INT          NOT NULL DEFAULT 0,
    -- The plan feature an owner needs to open this menu; NULL = open on every plan.
    feature_code  VARCHAR(64)  REFERENCES plan_features(code) ON DELETE SET NULL ON UPDATE CASCADE,
    -- LOCK = shown with a lock and an upgrade card; HIDE = not shown at all.
    when_locked   VARCHAR(8)   NOT NULL DEFAULT 'LOCK' CHECK (when_locked IN ('LOCK', 'HIDE')),
    -- Server addresses this page uses (Ant patterns, comma separated). Locking the menu blocks these too.
    api_paths     TEXT,
    -- Never lockable (an owner must always reach Home, Subscription and Help to upgrade).
    always_open   BOOLEAN      NOT NULL DEFAULT FALSE,
    updated_at    TIMESTAMPTZ
);

INSERT INTO plan_menus (menu_key, audience, group_label, label, sort_order, feature_code, api_paths, always_open) VALUES
    -- Business owners
    ('/business/dashboard',         'BUSINESS', 'Overview',          'Home',                 10,  NULL, NULL, TRUE),
    ('/business/plan',              'BUSINESS', 'Overview',          'Subscription',         20,  NULL, NULL, TRUE),
    ('/business/organization',      'BUSINESS', 'Overview',          'Organization',         30,  NULL, NULL, FALSE),
    ('/business/verification',      'BUSINESS', 'Overview',          'Verification',         40,  NULL, NULL, FALSE),
    ('/business/support',           'BUSINESS', 'Overview',          'Help & support',       50,  NULL, NULL, TRUE),
    ('/business/reports',           'BUSINESS', 'Reports',           'Performance',          60,  NULL, '/api/business/insights/overview', FALSE),
    ('/business/reports/team',      'BUSINESS', 'Reports',           'Team',                 70,  'full_insights', '/api/business/insights/team', FALSE),
    ('/business/reports/customers', 'BUSINESS', 'Reports',           'Customers & services', 80,  'full_insights', '/api/business/insights/customers,/api/business/insights/export', FALSE),
    ('/business/front-desk',        'BUSINESS', 'Operations',        'Front desk',           90,  'front_desk', '/api/front-desk/**,/api/provider-tools/queue,/api/provider-tools/queue/**,/api/public/queue/*', FALSE),
    ('/business/bookings',          'BUSINESS', 'Operations',        'Bookings',             100, NULL, NULL, FALSE),
    ('/business/availability',      'BUSINESS', 'Operations',        'Availability',         110, NULL, NULL, FALSE),
    ('/business/booking-tools',     'BUSINESS', 'Operations',        'Booking tools',        120, NULL, NULL, FALSE),
    ('/business/payments',          'BUSINESS', 'Operations',        'Payments',             130, NULL, NULL, FALSE),
    ('/business/staff-schedule',    'BUSINESS', 'Team operations',   'Staff schedule',       140, 'staff_tools', '/api/staff-ops/rota,/api/staff-ops/rota/**', FALSE),
    ('/business/time-off',          'BUSINESS', 'Team operations',   'Time off & swaps',     150, 'staff_tools', '/api/staff-ops/leave,/api/staff-ops/leave/**,/api/staff-ops/swaps,/api/staff-ops/swaps/**', FALSE),
    ('/business/attendance',        'BUSINESS', 'Team operations',   'Attendance',           160, 'staff_tools', '/api/staff-ops/clock/**,/api/staff-ops/attendance,/api/staff-ops/attendance/**', FALSE),
    ('/business/team-pay',          'BUSINESS', 'Team operations',   'Commission & pay',     170, 'staff_tools', '/api/staff-ops/pay,/api/staff-ops/pay/**,/api/staff-ops/commission,/api/staff-ops/commission/**,/api/staff-ops/targets,/api/staff-ops/targets/**', FALSE),
    ('/business/checklists',        'BUSINESS', 'Team operations',   'Checklists',           180, 'staff_tools', '/api/staff-ops/checklists,/api/staff-ops/checklists/**', FALSE),
    ('/business/branches',          'BUSINESS', 'Locations & team',  'Branches',             190, NULL, NULL, FALSE),
    ('/business/staff',             'BUSINESS', 'Locations & team',  'Staff',                200, NULL, NULL, FALSE),
    ('/business/staff-services',    'BUSINESS', 'Locations & team',  'Staff rates',          210, NULL, NULL, FALSE),
    ('/business/services',          'BUSINESS', 'Catalog',           'Services',             220, NULL, NULL, FALSE),
    ('/business/packages',          'BUSINESS', 'Catalog',           'Packages',             230, 'packages', NULL, FALSE),
    ('/business/peak-pricing',      'BUSINESS', 'Catalog',           'Peak pricing',         240, 'peak_pricing', NULL, FALSE),
    ('/business/gallery',           'BUSINESS', 'Catalog',           'Gallery',              250, NULL, NULL, FALSE),
    -- Solo providers
    ('/provider/dashboard',         'PROVIDER', 'Overview',          'Dashboard',            10,  NULL, NULL, TRUE),
    ('/provider/analytics',         'PROVIDER', 'Overview',          'Reports',              20,  NULL, NULL, FALSE),
    ('/provider/plan',              'PROVIDER', 'Overview',          'Subscription',         30,  NULL, NULL, TRUE),
    ('/provider/verification',      'PROVIDER', 'Overview',          'Verification',         40,  NULL, NULL, FALSE),
    ('/provider/support',           'PROVIDER', 'Overview',          'Help & support',       50,  NULL, NULL, TRUE),
    ('/provider/bookings',          'PROVIDER', 'Operations',        'Bookings',             60,  NULL, NULL, FALSE),
    ('/provider/calendar',          'PROVIDER', 'Operations',        'Calendar',             70,  NULL, NULL, FALSE),
    ('/provider/requests',          'PROVIDER', 'Operations',        'Requests',             80,  NULL, NULL, FALSE),
    ('/provider/quotes',            'PROVIDER', 'Operations',        'Quotes',               90,  NULL, NULL, FALSE),
    ('/provider/jobs',              'PROVIDER', 'Operations',        'Jobs',                 100, NULL, NULL, FALSE),
    ('/provider/customers',         'PROVIDER', 'Operations',        'Customers',            110, NULL, NULL, FALSE),
    ('/provider/availability',      'PROVIDER', 'Operations',        'Availability',         120, NULL, NULL, FALSE),
    ('/provider/booking-tools',     'PROVIDER', 'Operations',        'Booking tools',        130, NULL, NULL, FALSE),
    ('/provider/front-desk',        'PROVIDER', 'Operations',        'Front desk',           140, 'front_desk', '/api/front-desk/**,/api/provider-tools/queue,/api/provider-tools/queue/**,/api/public/queue/*', FALSE),
    ('/provider/payments',          'PROVIDER', 'Operations',        'Payments',             150, NULL, NULL, FALSE),
    ('/provider/service-areas',     'PROVIDER', 'Coverage & catalog','Service areas',        160, 'home_service', NULL, FALSE),
    ('/provider/services',          'PROVIDER', 'Coverage & catalog','Services',             170, NULL, NULL, FALSE),
    ('/provider/gallery',           'PROVIDER', 'Coverage & catalog','Gallery',              180, NULL, NULL, FALSE)
ON CONFLICT (menu_key) DO NOTHING;
