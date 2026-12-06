# Compliance landscape for a Java 25 / PostgreSQL data-access layer (as of 2026-11-21)

Engineering research, not legal advice. Anything I could not confirm from a primary source is marked UNVERIFIED.

## 1. Requirements

**HIPAA today (45 CFR 164.312).**
- Standards are access control, audit controls, integrity, person/entity authentication and transmission security. Unique user identification and emergency access are Required; automatic logoff, encryption at rest and in transit, and the integrity mechanism are Addressable ([LII 164.312](https://www.law.cornell.edu/cfr/text/45/164.312)).
- A data layer can carry: per-user attribution, encryption, a record of activity, and integrity/authenticity of stored values. Emergency access, log review, MFA and risk analysis are organisational.
- NIST's sample question for audit scope lists "creating ePHI, accessing ePHI, modifying ePHI, transmitting ePHI, and/or deleting" ([SP 800-66r2, Table 22](https://nvlpubs.nist.gov/nistpubs/SpecialPublications/NIST.SP.800-66r2.pdf)). Reads are in the expected scope.
- The breach safe harbor guidance says decryption tools should be stored "at a location separate from the data", and names FIPS 140-2 validated processes for data in motion ([74 FR 42740](https://www.govinfo.gov/content/pkg/FR-2009-08-24/html/E9-20169.htm)).

**NPRM status: not final.**
- The only Federal Register document under RIN 0945-AA22 is the 2025-01-06 proposed rule ([FR API](https://www.federalregister.gov/api/v1/documents.json?conditions[regulation_id_number]=0945-AA22&order=newest)).
- The Unified Agenda lists it under Long-Term Actions with final action 07/2027 ([reginfo](https://www.reginfo.gov/public/do/eAgendaViewRule?pubId=202510&RIN=0945-AA22)).
- Proposed 164.312 text: "Encrypt all [ePHI] at rest and in transit" with four narrow exceptions, real-time activity monitoring and recording, MFA, separate administrative identities, and network segmentation. Compliance would be 180 days after a 60-day effective date ([govinfo](https://www.govinfo.gov/content/pkg/FR-2025-01-06/html/2024-30983.htm)).
- UNVERIFIED: the HHS fact sheet wording (hhs.gov returned 403).

**SOC 2.**
- A revised Trust Services Criteria draft is out for comment. It renumbers logical access CC6.1–6.8 to CC5.1–5.6, change management CC8 to CC7.1–7.3, and splits C1.1; it applies to reports issued after 2027-12-31 ([Schellman, 2026-11-06](https://www.schellman.com/blog/soc-2-is-getting-an-update-what-the-revised-trust-services-criteria-mean-for-your-organization)). Do not hard-code criterion IDs.
- UNVERIFIED: the criteria text itself; the AICPA PDF is gated ([AICPA](https://www.aicpa-cima.com/resources/download/2017-trust-services-criteria-with-revised-points-of-focus-2022)). SOC 2 is evidence-driven, so what the data layer contributes is provable controls: generated policy DDL under change control, access logs, and encryption with key separation.

**FIPS 140-3.**
- The JDK's built-in providers are not CMVP-validated (per Oracle's Jipher docs, via search excerpt: [Jipher guide](https://docs.oracle.com/en/java/java-components/jipher/10/jipher-user-guide/jipher-fips-140-compliance.html)).
- BC-FJA 2.1.1 holds certificate #4943, active to 2030-01-16, tested on Java 8/11/17/21 and not 25 ([CMVP](https://csrc.nist.gov/projects/cryptographic-module-validation-program/certificate/4943)).
- ACCP-FIPS relies on AWS-LC's certificates (search excerpt: [ACCP repo](https://github.com/corretto/amazon-corretto-crypto-provider)).
- FedRAMP keeps the validated-module requirement, per its 2025-01-16 policy (UNVERIFIED directly, search excerpt only: [policy PDF](https://www.fedramp.gov/assets/resources/documents/FedRAMP_Policy_for_Cryptographic_Module_Selection_v1.1.0.pdf)).
- GraalVM native image captures providers at build time; "New security providers cannot be registered at run time by default" ([GraalVM](https://www.graalvm.org/dev/reference-manual/native-image/dynamic-features/JCASecurityServices/)). UNVERIFIED: BC-FIPS support in native image.
- Implication: the library must take its JCA provider by configuration, never hard-code `SunJCE`, and document a build-time provider recipe for native images.

## 2. Field-level encryption designs

- **AWS Database Encryption SDK.** One material description per record holds the wrapped data key; the encryption context binds the logical table name and primary key; key commitment and optional ECDSA are included ([concepts](https://docs.aws.amazon.com/database-encryption-sdk/latest/devguide/concepts.html)). The hierarchical keyring caches KMS-protected branch keys with a TTL, so 10,000 encrypts cost one KMS call instead of 10,000, and it supports per-tenant branch keys and versioned rotation ([keyring](https://docs.aws.amazon.com/database-encryption-sdk/latest/devguide/use-hierarchical-keyring.html)).
- **Searchable encryption (AWS).** Beacons are truncated HMACs, deliberately colliding to blunt frequency analysis; the beacon key is never rotated ([beacons](https://docs.aws.amazon.com/database-encryption-sdk/latest/devguide/beacons.html)).
- **AWS Encryption SDK.** Fresh data key per message by default; caching is optional and bounded by thresholds ([docs](https://docs.aws.amazon.com/encryption-sdk/latest/developer-guide/data-key-caching.html)).
- **Tink.** `KmsEnvelopeAead` makes one KMS RPC per operation; a KMS-wrapped keyset is the alternative that "can limit the calls" ([Tink](https://developers.google.com/tink/client-side-encryption)). Its associated-data example is exactly ciphertext swapping between patients ([AEAD](https://developers.google.com/tink/aead)).
- **MongoDB.** A CMK wraps DEKs kept in a key vault collection. Rotation rewraps DEKs and leaves data untouched; deleting a DEK makes its fields "permanently unreadable", which is crypto-shredding ([keys](https://www.mongodb.com/docs/manual/core/queryable-encryption/fundamentals/keys-key-vaults/)). Deterministic encryption is "susceptible to frequency analysis" at low cardinality ([CSFLE](https://www.mongodb.com/docs/manual/core/csfle/fundamentals/encryption-algorithms/)).
- **CipherStash.** Key per value, derived from a server seed plus a client key, fetched in bulk; a keyset per tenant ([ZeroKMS](https://cipherstash.com/docs/stack/cipherstash/kms)).
- **Vault Transit.** Versioned keys, `rewrap` without exposing plaintext, `min_decryption_version`, convergent mode, and rotation before about 2^32 AES-GCM encryptions per key version ([Transit](https://developer.hashicorp.com/vault/docs/secrets/transit)).
- **pgcrypto.** "All the data and passwords move between pgcrypto and client applications in clear text"; you must trust the DBA ([docs](https://www.postgresql.org/docs/current/pgcrypto.html)).
- **pgsodium / Supabase Vault.** Supabase deprecates pgsodium's server key management and transparent column encryption "due to their high level of operational complexity and misconfiguration risk" ([Supabase](https://supabase.com/docs/guides/database/extensions/pgsodium)). Vault remains, binding row columns as associated data ([Vault](https://supabase.com/docs/guides/database/vault)).
- **Acra.** Master key in a KMS, per-client storage keys wrapping per-field DEKs ([keys](https://docs.cossacklabs.com/acra/security-controls/key-management/)). UNVERIFIED: its rotation mechanics.
- **Nonces.** AES-GCM has "the strictest limits"; AES-GCM-SIV leaks only equality on nonce reuse ([Tink](https://developers.google.com/tink/aead), [RFC 8452](https://www.rfc-editor.org/rfc/rfc8452.html)). A fresh key per value makes nonce reuse a non-issue, so the described design is safe here, only expensive.

## 3. Row-level security in production

- **Bypass.** Superusers and `BYPASSRLS` roles always bypass; owners bypass unless `FORCE` is set. Constraints "always bypass row security", so unique and foreign keys are covert channels. Policies that sub-select other tables can race ([PG docs](https://www.postgresql.org/docs/current/ddl-rowsecurity.html)).
- **Views.** Views apply the owner's policies unless `security_invoker = true` ([CREATE VIEW](https://www.postgresql.org/docs/current/sql-createview.html)).
- **Replication.** A replication role with `SUPERUSER` or `BYPASSRLS` does not execute publisher policies ([docs](https://www.postgresql.org/docs/current/logical-replication-security.html)). CDC consumers therefore see every tenant.
- **Statistics.** Statistics once leaked hidden rows through non-leakproof operators (CVE-2019-10130); the fix restricts non-leakproof operators from using statistics on RLS tables ([advisory](https://www.postgresql.org/support/security/CVE-2019-10130/)).
- **Performance.** Supabase measured `(select fn())` initplan wrapping at 179 ms → 9 ms, and 178,000 ms → 12 ms for a role lookup; a missing index cost 171 ms versus under 0.1 ms ([Supabase](https://supabase.com/docs/guides/troubleshooting/rls-performance-and-best-practices-Z5Jjwv)).
- **Pooling.** PgBouncer transaction mode never supports `SET` ([PgBouncer](https://www.pgbouncer.org/features.html)). `SET LOCAL` ends with the transaction ([SET](https://www.postgresql.org/docs/current/sql-set.html)). Tenant context must be transaction-local.
- **Vendor guidance.**
  - Crunchy recommends a session variable over per-tenant users ([Crunchy](https://www.crunchydata.com/blog/row-level-security-for-tenants-in-postgres)).
  - The Citus-based Azure doc uses one role per tenant ([Microsoft](https://learn.microsoft.com/en-us/azure/cosmos-db/postgresql/concepts-row-level-security)).
  - UNVERIFIED: AWS guidance; the page would not load, and I saw only a search excerpt saying owners bypass unless `FORCE` is set ([AWS blog](https://aws.amazon.com/blogs/database/multi-tenant-data-isolation-with-postgresql-row-level-security/)).
- **Authorization systems.**
  - Zanzibar answers checks centrally at under 10 ms p95 ([paper](https://research.google/pubs/zanzibar-googles-consistent-global-authorization-system/)).
  - SpiceDB and OpenFGA filter lists by pre- or post-filtering, not RLS ([SpiceDB](https://authzed.com/docs/spicedb/concepts/querying-data), [OpenFGA](https://openfga.dev/docs/interacting/search-with-permissions)).
  - Cedar is forbid-overrides-permit with default deny ([Cedar](https://docs.cedarpolicy.com/auth/authorization.html)).
  - Oso's local authorization returns SQL fragments for a `WHERE` clause ([Oso](https://www.osohq.com/docs/develop/facts/local-authorization)).
  - Compiling a model to SQL filters is proven (Oso). I found no mature precedent for compiling one into forced RLS policies; the one project found calls itself experimental ([pgzan](https://github.com/brahmlower/pgzan)).

## 4. Audit

- **pgaudit.** Session mode logs statement classes; object mode logs per relation. READ logs statement text, parameters only if enabled, and at most a row count, never which rows. It "is not possible to reliably audit superusers", and logging is not transactional ([pgaudit](https://raw.githubusercontent.com/pgaudit/pgaudit/main/README.md)).
- **Read audit in practice.** It is done at the API layer. Medplum emits one AuditEvent per REST interaction, including each read inside a batch, streamed to logs ([Medplum](https://www.medplum.com/docs/integration/log-streaming)). Row-level read audit inside Postgres has no native mechanism: SELECT triggers do not exist.
- **Cost.** Query-level is cheap but cannot name patients. API-level names the record and the user, at one write per read.
- **Retention.** The six-year rule (164.316(b)(2)) covers policies and records of required "actions, activities, or assessments"; it does not name audit logs ([LII 164.316](https://www.law.cornell.edu/cfr/text/45/164.316)). Accounting of disclosures looks back six years and excludes treatment, payment and operations ([164.528](https://www.law.cornell.edu/cfr/text/45/164.528)).
- **Tamper evidence.** S3 Object Lock compliance mode is WORM even against root, with legal hold ([AWS](https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-lock.html)). UNVERIFIED: hash-chain practice and system-versioned temporal tables in Postgres.

## 5. PHI-safe observability

- **OpenTelemetry.** Parameterized `db.query.text` is collected by default and not sanitized; non-parameterized text only if literals are replaced with `?`. `db.query.parameter.<key>` is opt-in because "values may contain PII" ([semconv](https://opentelemetry.io/docs/specs/semconv/db/database-spans/)).
- **Postgres logs.** With `log_statement`, bind values "are included". `log_parameter_max_length` defaults to -1 (full); `log_parameter_max_length_on_error` defaults to 0 ([logging](https://www.postgresql.org/docs/current/runtime-config-logging.html)). `auto_explain` logs parameters in full by default ([auto_explain](https://www.postgresql.org/docs/current/auto-explain.html)).
- **pg_stat_statements.** It normalizes constants, but they may appear "when there is a high rate of entry deallocations" ([docs](https://www.postgresql.org/docs/current/pgstatstatements.html)).
- **Error messages.** "Failing row contains" echoes values the user supplied or may SELECT; it prints nothing for RLS tables ([pgsql-general, 2019](https://www.postgresql.org/message-id/13631.1561047413%40sss.pgh.pa.us)).
- Application-side encryption is the real mitigation: parameters are already ciphertext. Blind-index inputs and unencrypted PHI columns still leak.

## 6. Who sells this

- **Evervault.** All cryptography runs inside a Nitro Enclave; customers never hold keys ([Evervault](https://docs.evervault.com/security/evervault-encryption)).
- **Skyflow.** An isolating vault with tokenization and policy-based access ([Skyflow](https://www.skyflow.com/hipaa-compliance)).
- **Basis Theory.** Tokens plus a proxy, so plaintext never touches customer systems ([proxy docs](https://developers.basistheory.com/docs/concepts/proxies/); search excerpt only).
- **Aptible.** A BAA, HITRUST inheritance and "100% of HIPAA's required infrastructure controls" ([Aptible](https://www.aptible.com/docs/core-concepts/security-compliance/overview)).
- **Medplum.** Server-side access policies with hidden fields, plus certifications ([policies](https://www.medplum.com/docs/access/access-policies), [compliance](https://www.medplum.com/docs/compliance)).
- UNVERIFIED: VGS and Piiano architecture.
- Pattern: buyers pay for scope reduction, a signed BAA with inherited attestations, and key custody outside the application's trust boundary. A library provides none of these by itself; it can only make the customer's own evidence cheap to produce.

## Weak points of the described design

1. **In-process KEK only.** Keys sit beside the application, against HHS's "separate location" guidance, and no competitor ships without a KMS.
2. **No read audit.** NIST lists "accessing ePHI" in audit scope, and the NPRM would require recording all activity.
3. **Key per value with no hierarchy.** A KMS adapter would mean one call per value. AWS, Tink and MongoDB all cache an intermediate key instead.
4. **AAD binding unstated.** Without table, column, row and tenant in the AAD, ciphertexts can be swapped between patients.
5. **RLS bypass surface.** Owners, `BYPASSRLS`, default views, replication and constraint channels all sit outside generated policies. Compiling a grant model into RLS is unproven at scale, and policy sub-selects race.
6. **Session context under pooling.** Anything but transaction-local settings fails or leaks under PgBouncer transaction mode.
7. **No FIPS path.** JDK default providers are unvalidated, and native images freeze the provider list.
8. **No search on encrypted fields, rotation or shredding.** These are table stakes in every design above.
9. **Audit trail integrity.** Rows in the same database are only as append-only as the owner role allows.

## Smallest set of additions that would let an auditor say yes

1. A KMS `KeyProvider` with a cached, versioned intermediate key (per tenant) and a key-version prefix on ciphertext. This gives rotation by rewrap and crypto-shredding by key deletion.
2. Mandatory AAD of tenant, table, column and primary key.
3. Read-access audit at the repository/API level: who, which record, when, why. Export it to WORM storage with a documented retention setting.
4. Hardened RLS codegen: `FORCE`, a non-owner runtime role without `BYPASSRLS`, transaction-local context, initplan-wrapped lookups, `security_invoker` views, and a startup check that refuses to run otherwise.
5. A configurable JCA provider with a documented BC-FIPS or ACCP-FIPS recipe.
6. A PHI-safe telemetry default (parameterized text only, no parameter capture) plus a documented Postgres logging baseline.

Retention and legal hold beyond the audit export can wait; no verified source above makes them a data-layer blocker.