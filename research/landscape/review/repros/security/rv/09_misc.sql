\echo === M1 CREATE PUBLICATION FOR ALL TABLES as non-superuser owner
SET ROLE mono_owner; CREATE PUBLICATION rv_pub FOR ALL TABLES; RESET ROLE;
\echo === M2 audit row content for an @Encrypted column
SET app.tenant = '00000000-0000-0000-0000-0000000000aa';
INSERT INTO monolith_grant VALUES ('unknown','patient','*','owner','allow');
INSERT INTO patient VALUES ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-0000000000aa','Jane Roe','\x03013000'::bytea);
SELECT quote_literal(actor) actor, action, new_row FROM patient_audit;
RESET app.tenant;
\echo === M3 app role given SELECT on the audit table (as ComplianceIT does) reads every tenant
GRANT SELECT ON acct_audit TO mono_app; GRANT INSERT, DELETE ON monolith_grant, monolith_role_member TO mono_app;
ALTER TABLE note ADD PRIMARY KEY (id);
SET ROLE mono_app;
BEGIN; SELECT set_config('app.tenant','acme',true);
SELECT DISTINCT new_row->>'org' AS tenant_in_audit FROM acct_audit;
\echo === M4 app role with write on grant tables (needed for Grants API "in the same transaction"): self-grant
SELECT set_config('app.actor','mallory',true);
SELECT count(*) AS before FROM note;
INSERT INTO monolith_role_member VALUES ('mallory','admin');
SELECT id FROM note;
DELETE FROM monolith_grant WHERE effect = 'deny';
ROLLBACK;
\echo === M5 with a primary key: cross-tenant id existence probe and id squatting
BEGIN; SELECT set_config('app.tenant','acme',true), set_config('app.actor','root',true);
INSERT INTO note VALUES ('n-globex-1','acme','probe');
ROLLBACK;
BEGIN; SELECT set_config('app.tenant','acme',true), set_config('app.actor','root',true);
INSERT INTO note VALUES ('n-does-not-exist','acme','probe');
ROLLBACK;
\echo === M6 constraint error detail under RLS (hidden?) 
BEGIN; SELECT set_config('app.tenant','acme',true);
INSERT INTO acct VALUES (gen_random_uuid(),'acme',NULL);
ROLLBACK;
