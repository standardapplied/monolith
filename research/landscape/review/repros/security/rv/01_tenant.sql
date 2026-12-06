\echo === T1 fresh session, nothing set: fail closed?
SELECT current_setting('app.tenant', true) IS NULL AS tenant_is_null;
SELECT count(*) AS visible FROM acct;
INSERT INTO acct VALUES (gen_random_uuid(), 'acme', 1);
\echo === T2 correct use in a transaction
BEGIN; SELECT set_config('app.tenant','acme',true); INSERT INTO acct VALUES (gen_random_uuid(), 'acme', 10); SELECT org, balance FROM acct; COMMIT;
\echo === T3 same session AFTER the transaction (pool reuse): setting is now '' not NULL
SELECT current_setting('app.tenant', true) IS NULL AS tenant_is_null, quote_literal(current_setting('app.tenant', true)) AS tenant;
RESET ALL;
SELECT quote_literal(current_setting('app.tenant', true)) AS tenant_after_reset_all;
\echo === T4 a request that FORGETS the tenant now writes into tenant '' and it succeeds (not denied)
INSERT INTO acct VALUES (gen_random_uuid(), '', 666) RETURNING org, balance;
SELECT org, balance FROM acct;
\echo === T5 PgSession.tenant outside a transaction is a silent no-op
SELECT set_config('app.tenant','acme',true);
SELECT quote_literal(current_setting('app.tenant', true)) AS tenant_next_statement;
SELECT org, balance FROM acct;
\echo === T6 uuid tenant column after a prior transaction: error instead of no rows
SELECT count(*) FROM patient;
\echo === T7 cross-tenant write / tenant-column update / RETURNING
BEGIN; SELECT set_config('app.tenant','acme',true);
INSERT INTO acct VALUES (gen_random_uuid(), 'globex', 9);
ROLLBACK;
BEGIN; SELECT set_config('app.tenant','acme',true);
UPDATE acct SET org = 'globex' WHERE org = 'acme';
ROLLBACK;
\echo === T8 the app role picks any tenant (trust model)
BEGIN; SELECT set_config('app.tenant','globex',true); SELECT org, balance FROM acct; UPDATE acct SET balance = 0 RETURNING org, balance; ROLLBACK;
\echo === T9 session-level SET by the app role also works
SET app.tenant = 'globex'; SELECT org, balance FROM acct; RESET app.tenant;
