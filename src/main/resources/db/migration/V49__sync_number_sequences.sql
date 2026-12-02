-- Document numbers (REQ-, INV-, RCT-, SUP-YYYY-NNNNNN) come from sequences. After a database restore or a copy
-- from another environment, a sequence can sit behind numbers already in the table, and the next request then
-- fails on the unique constraint. Move every sequence past the highest number already used.
DO $$
DECLARE
    r RECORD;
    top BIGINT;
BEGIN
    FOR r IN
        SELECT * FROM (VALUES
            ('payment_request_seq', 'subscription_invoices',   'request_number'),
            ('invoice_number_seq',  'subscription_invoices',   'invoice_number'),
            ('receipt_number_seq',  'booking_payment_records', 'receipt_number'),
            ('support_ticket_seq',  'support_tickets',         'ticket_number')
        ) AS t(seq, tbl, col)
    LOOP
        EXECUTE format(
            'SELECT max(NULLIF(regexp_replace(%I, ''^.*-'', ''''), '''')::bigint) FROM %I WHERE %I ~ ''-[0-9]+$''',
            r.col, r.tbl, r.col) INTO top;
        IF top IS NOT NULL THEN
            EXECUTE format('SELECT setval(%L, GREATEST(%s, (SELECT last_value FROM %I)))', r.seq, top, r.seq);
        END IF;
    END LOOP;
END $$;
