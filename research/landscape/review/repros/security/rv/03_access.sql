\echo === A1 baseline: alice (instance viewer) in tenant acme
BEGIN; SELECT set_config('app.tenant','acme',true), set_config('app.actor','alice',true); SELECT id FROM note ORDER BY 1; COMMIT;
\echo === A2 role grants are global across tenants: carol(clinician) just switches tenant
BEGIN; SELECT set_config('app.tenant','globex',true), set_config('app.actor','carol',true); SELECT id, body FROM note; COMMIT;
\echo === A3 principal namespace collision: an ACTOR whose id equals a ROLE name inherits the role grants
BEGIN; SELECT set_config('app.tenant','acme',true), set_config('app.actor','admin',true);
SELECT id FROM note ORDER BY 1; UPDATE note SET body = 'defaced by actor named admin' WHERE id = 'n-acme-1' RETURNING id, body; ROLLBACK;
\echo === A4 deny scoped per command: bob is denied viewer on n-acme-2 but his editor allow still lets him UPDATE and DELETE it blind
BEGIN; SELECT set_config('app.tenant','acme',true), set_config('app.actor','bob',true);
SELECT id FROM note ORDER BY 1;
UPDATE note SET body = 'overwritten by denied bob';
DELETE FROM note;
ROLLBACK;
\echo === A5 a deny whose relation is not in the read/write sets is silently ignored
RESET ROLE;
