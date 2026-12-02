-- Priority support is now applied by the app: tickets from plans with it open as HIGH (URGENT for payment and
-- subscription topics) and go to the top of the admin support queue.
UPDATE plan_features SET enforced = TRUE, description = 'Support tickets go to the top of the queue.' WHERE code = 'priority_support';
