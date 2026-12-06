TRUNCATE note, doc, patient, acct, monolith_grant, monolith_role_member;
INSERT INTO note VALUES ('n-acme-1','acme','acme secret 1'), ('n-acme-2','acme','acme secret 2'), ('n-globex-1','globex','globex secret');
INSERT INTO doc VALUES ('00000000-0000-0000-0000-00000000000a','acme','acme doc'), ('00000000-0000-0000-0000-00000000000b','globex','globex doc');
INSERT INTO monolith_grant VALUES
 ('alice','note','n-acme-1','viewer','allow'),
 ('clinician','note','*','viewer','allow'),
 ('admin','note','*','editor','allow'),
 ('admin','note','*','viewer','allow'),
 ('bob','note','*','viewer','allow'), ('bob','note','*','editor','allow'),
 ('bob','note','n-acme-2','viewer','deny');
INSERT INTO monolith_role_member VALUES ('carol','clinician'), ('root','admin');
