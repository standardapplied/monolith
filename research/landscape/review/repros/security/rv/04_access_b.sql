BEGIN; SELECT set_config('app.tenant','acme',true), set_config('app.actor','alice',true); SELECT id FROM note ORDER BY 1; COMMIT;
\echo === A6 no primary key: writer with instance grant inserts duplicate ids; id column is updatable under WITH CHECK only
BEGIN; SELECT set_config('app.tenant','acme',true), set_config('app.actor','bob',true);
INSERT INTO note VALUES ('n-acme-1','acme','duplicate id row');
SELECT id, body FROM note WHERE id = 'n-acme-1';
ROLLBACK;
\echo === A7 the app role reads the whole grant graph of every tenant
SELECT count(*) AS grants_visible FROM monolith_grant; SELECT * FROM monolith_role_member;
\echo === A8 the app role cannot write grants with docs-prescribed privileges
INSERT INTO monolith_grant VALUES ('mallory','note','*','viewer','allow');
