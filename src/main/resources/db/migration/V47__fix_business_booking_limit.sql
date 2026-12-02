-- V46 turned every limit >= 999 into -1 (unlimited) to retire the old "999 = unlimited" convention, which also
-- caught Business's real 2,500 bookings / month. Only -1 means unlimited from now on.
UPDATE plan_entitlements e
   SET value = '2500'
  FROM subscription_plans p
 WHERE p.id = e.plan_id AND p.code = 'BUSINESS' AND e.entitlement_code = 'max_bookings_monthly' AND e.value = '-1';
