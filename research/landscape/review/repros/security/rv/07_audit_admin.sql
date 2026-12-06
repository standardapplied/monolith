\echo === audit rows so far
SELECT audit_id, quote_literal(actor) actor, action, new_row->>'balance' bal FROM acct_audit ORDER BY 1;
\echo === U6 audit table privileges / RLS / who owns the definer function
SELECT relname, relrowsecurity, relforcerowsecurity FROM pg_class WHERE relname IN ('acct_audit','patient_audit','monolith_grant','monolith_role_member');
SELECT proname, prosecdef, pg_get_userbyid(proowner) owner, proacl FROM pg_proc WHERE proname LIKE '%audit%';
SET ROLE mono_owner;
\echo === U7 OWNER (the role that ran the DDL; in many deployments = the app/migration role)
BEGIN;
TRUNCATE acct;                      -- wipes data, no audit row (row triggers do not fire)
SELECT count(*) AS audit_rows_for_truncate FROM acct_audit WHERE action NOT IN ('INSERT','UPDATE','DELETE');
ALTER TABLE acct DISABLE TRIGGER acct_audit_write;
INSERT INTO acct VALUES (gen_random_uuid(), 'acme', 31337);  -- owner is under FORCE RLS...
ALTER TABLE acct NO FORCE ROW LEVEL SECURITY;                -- ...until it turns it off
INSERT INTO acct VALUES (gen_random_uuid(), 'acme', 31337);
SELECT count(*) AS owner_sees_all_tenants FROM acct;
SELECT count(*) AS audit_rows_31337 FROM acct_audit WHERE new_row->>'balance' = '31337';
UPDATE acct_audit SET actor = 'x';
ALTER TABLE acct_audit DISABLE TRIGGER acct_audit_guard;
UPDATE acct_audit SET actor = 'rewritten';
TRUNCATE acct_audit;
SELECT count(*) AS audit_rows_left FROM acct_audit;
ROLLBACK;
\echo === U8 TRUNCATE of the audit table alone, guard trigger still enabled
BEGIN; TRUNCATE acct_audit; SELECT count(*) AS audit_rows_left FROM acct_audit; ROLLBACK;
