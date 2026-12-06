\echo === I1 single-statement tenant hop: injected predicate calls set_config inside the WHERE clause
BEGIN; SELECT set_config('app.tenant','acme',true), set_config('app.actor','alice',true);
SELECT id, org, body FROM note WHERE body = 'zzz' OR (SELECT set_config('app.tenant','globex',true)) = 'globex';
SELECT id, org, body FROM note WHERE body = 'zzz' OR (SELECT set_config('app.actor','carol',true) || set_config('app.tenant','globex',true)) <> '';
ROLLBACK;
\echo === I2 same in one statement via UNION (first branch flips, second reads)
BEGIN; SELECT set_config('app.tenant','acme',true);
SELECT org, balance FROM acct WHERE org = 'nope' UNION ALL SELECT set_config('app.tenant','globex',true), 0 UNION ALL SELECT org, balance FROM acct;
ROLLBACK;
