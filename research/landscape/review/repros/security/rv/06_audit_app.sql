\echo === U1 app role: direct access to audit table
SELECT count(*) FROM acct_audit;
INSERT INTO acct_audit (actor, action) VALUES ('forged','INSERT');
TRUNCATE acct_audit;
ALTER TABLE acct DISABLE TRIGGER acct_audit_write;
\echo === U2 app role forges the actor (any value) and writes
BEGIN; SELECT set_config('app.tenant','acme',true), set_config('app.actor','dr.innocent',true);
UPDATE acct SET balance = balance - 1; COMMIT;
\echo === U3 same pooled session, next request forgets the actor: actor is '' (not unknown)
BEGIN; SELECT set_config('app.tenant','acme',true); UPDATE acct SET balance = balance - 1; COMMIT;
\echo === U4 COPY and ON CONFLICT paths
BEGIN; SELECT set_config('app.tenant','acme',true), set_config('app.actor','copier',true);
COPY acct FROM STDIN;
00000000-0000-0000-0000-0000000000c1	acme	77
\.
COMMIT;
\echo === U5 can the app call the SECURITY DEFINER function or reuse it on its own table to forge rows?
SELECT acct_audit_record();
CREATE TEMP TABLE acct (id uuid, org text, balance int);
CREATE TRIGGER t AFTER INSERT ON pg_temp.acct FOR EACH ROW EXECUTE FUNCTION public.acct_audit_record();
INSERT INTO pg_temp.acct VALUES (gen_random_uuid(), 'acme', 1);
