\set ON_ERROR_STOP on
DROP SCHEMA IF EXISTS public CASCADE; CREATE SCHEMA public;
DROP ROLE IF EXISTS mono_app; DROP ROLE IF EXISTS mono_owner;
CREATE ROLE mono_owner LOGIN;            -- non-superuser schema owner (runs the generated DDL)
CREATE ROLE mono_app LOGIN;              -- non-owner, non-superuser application role
GRANT ALL ON SCHEMA public TO mono_owner; GRANT USAGE ON SCHEMA public TO mono_app;
SET ROLE mono_owner;
-- Grants.SCHEMA verbatim (monolith-runtime Grants.java)
CREATE TABLE IF NOT EXISTS monolith_grant (
  principal text NOT NULL, resource text NOT NULL, resource_id text NOT NULL, relation text NOT NULL,
  effect text NOT NULL DEFAULT 'allow' CHECK (effect IN ('allow', 'deny')),
  PRIMARY KEY (principal, resource, resource_id, relation, effect));
CREATE INDEX IF NOT EXISTS monolith_grant_lookup ON monolith_grant (resource, resource_id, principal, effect);
CREATE TABLE IF NOT EXISTS monolith_role_member (actor text NOT NULL, role text NOT NULL, PRIMARY KEY (actor, role));
CREATE INDEX IF NOT EXISTS monolith_role_member_actor ON monolith_role_member (actor);
\i /rv/sql/patient.sql
\i /rv/sql/acct.sql
\i /rv/sql/note.sql
\i /rv/sql/doc.sql
-- privileges the docs prescribe/imply for the application role
GRANT SELECT, INSERT, UPDATE, DELETE ON patient, acct, note, doc TO mono_app;
GRANT SELECT ON monolith_grant, monolith_role_member TO mono_app;
RESET ROLE;
