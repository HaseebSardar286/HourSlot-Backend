-- Monthly plan prices in PKR (raised from 2,500 / 6,000 / 15,000).
UPDATE subscription_plans
   SET price = CASE code
                 WHEN 'STARTER'  THEN 0
                 WHEN 'STUDIO'   THEN 3500
                 WHEN 'BUSINESS' THEN 8500
                 WHEN 'CHAIN'    THEN 20000
                 ELSE price END,
       currency = 'PKR';
