-- Removes ONLY the demo data created by demo_seed.sql, demo_accounts.sql and demo_activity.sql:
--   businesses / organizations whose slug starts with 'demo-'
--   users whose email ends with '@duemet-demo.example'
-- plus every row that depends on them, found through the database's own foreign keys.
-- Audit-style columns that merely point at a demo user (updated_by, reviewed_by_user_id, ...)
-- are set to NULL instead, so real rows are never deleted. Real data is untouched.
--
--   psql "<connection>" -f scripts/demo_wipe.sql

BEGIN;

-- Recursively delete rows of `tbl` whose id is in `ids`, after clearing everything that references them.
CREATE FUNCTION pg_temp.purge(tbl TEXT, ids BIGINT[]) RETURNS VOID LANGUAGE plpgsql AS $$
DECLARE
  fk RECORD;
  child_ids BIGINT[];
BEGIN
  IF ids IS NULL OR cardinality(ids) = 0 THEN RETURN; END IF;

  FOR fk IN
    SELECT kcu.table_name AS child, kcu.column_name AS col, c.is_nullable = 'YES' AS nullable
    FROM information_schema.table_constraints tc
    JOIN information_schema.key_column_usage kcu
      ON kcu.constraint_name = tc.constraint_name AND kcu.table_schema = tc.table_schema
    JOIN information_schema.constraint_column_usage ccu
      ON ccu.constraint_name = tc.constraint_name AND ccu.table_schema = tc.table_schema
    JOIN information_schema.columns c
      ON c.table_schema = kcu.table_schema AND c.table_name = kcu.table_name AND c.column_name = kcu.column_name
    WHERE tc.constraint_type = 'FOREIGN KEY' AND tc.table_schema = 'public' AND ccu.table_name = tbl
      AND kcu.table_name <> tbl
  LOOP
    IF fk.nullable AND fk.col IN ('updated_by', 'reviewed_by_user_id', 'granted_by', 'invited_by',
                                  'changed_by_user_id', 'changed_by', 'invited_by_user_id', 'created_by') THEN
      EXECUTE format('UPDATE %I SET %I = NULL WHERE %I = ANY($1)', fk.child, fk.col, fk.col) USING ids;
    ELSIF NOT EXISTS (SELECT 1 FROM information_schema.columns
                      WHERE table_schema = 'public' AND table_name = fk.child AND column_name = 'id') THEN
      -- Link tables without an id (e.g. business_categories): nothing hangs off them.
      EXECUTE format('DELETE FROM %I WHERE %I = ANY($1)', fk.child, fk.col) USING ids;
    ELSE
      EXECUTE format('SELECT array_agg(id) FROM %I WHERE %I = ANY($1)', fk.child, fk.col) INTO child_ids USING ids;
      PERFORM pg_temp.purge(fk.child, child_ids);
    END IF;
  END LOOP;

  EXECUTE format('DELETE FROM %I WHERE id = ANY($1)', tbl) USING ids;
END $$;

DO $$
DECLARE
  v_orgs BIGINT[];
  v_biz BIGINT[];
  v_users BIGINT[];
BEGIN
  SELECT array_agg(id) INTO v_biz FROM businesses WHERE slug LIKE 'demo-%';
  SELECT array_agg(id) INTO v_orgs FROM organizations WHERE slug LIKE 'demo-%';
  SELECT array_agg(id) INTO v_users FROM users WHERE email LIKE '%@duemet-demo.example';

  -- Demo gallery files are plain rows keyed by owner, not a foreign key.
  DELETE FROM media_assets
  WHERE owner_type = 'BUSINESS' AND owner_id = ANY(COALESCE(v_biz, '{}')) AND storage_key LIKE 'demo/%';

  PERFORM pg_temp.purge('businesses', v_biz);
  PERFORM pg_temp.purge('organizations', v_orgs);
  PERFORM pg_temp.purge('users', v_users);

  RAISE NOTICE 'Removed % demo businesses, % organizations, % users.',
    COALESCE(cardinality(v_biz), 0), COALESCE(cardinality(v_orgs), 0), COALESCE(cardinality(v_users), 0);
END $$;

COMMIT;
