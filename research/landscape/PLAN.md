# Monolith 1.0 plan (draft for discussion)

2026-11-21. Follows the landscape study in `README.md`. First users: two greenfield client
projects and CounterSign. Nothing here is decided until Uday confirms it.

## What Monolith is

The data layer for regulated, greenfield Java systems on PostgreSQL: typed queries, a durable queue,
live views, and an evidence trail, where the compliant path is the only path that compiles.

**Fixed:** Postgres only. No JDBC. Java 25 baseline (GraalVM tracks 25). Errors are `Result<T>`.
Greenfield only; no interop with JDBC or Spring. Zero runtime dependencies in the core.

**Decided 2026-11-21:** Java, not Rust, for Monolith and Helios. Monolith is a batteries-included
library for the Java community.

**Decided 2026-11-22** (Uday, after the spike and the review): Java confirmed. The transport is a
pure-Java wire client; libpq is out (`~/workspace/monolith-spike/RESULTS.md`). 0.2.0 is a prototype:
the rebuild starts from specs against the 27 requirements in `review/README.md`, and the repository
carries a do-not-use notice.

**Also decided 2026-11-22:** queries are `@Sql` interface methods; `tx.get` beside `tx.run`; signed
principal context (subject to spike S1); no dynamic SQL in 1.0; rebuild on `main` with the prototype
on a `prototype-0.2` branch, next version `1.0.0-alpha.1`; PostgreSQL 17 minimum, TLS 1.3 only.
Notice: https://github.com/standardapplied/monolith/pull/1.

**Design documents:** `design/01-core-api.md`, `design/02-wire-client.md`,
`design/03-query-check-and-codegen.md` (accepted 2026-11-22: no `Optional`, `@Nullable` instead;
compliance annotations stay on `@Table` records; columns are hand-written migrations). Next: 04 vault, 05 ledger, 06 migrator, 07 queue, 08 live
views.

**Proposed:** Run first on
GCP (Cloud SQL for PostgreSQL 17+, Cloud KMS), with a second key provider for a private cloud.

## Non-negotiable properties

Each is enforced by the compiler, the build, or a start-up check, never by a convention.

1. **No query without a schema check.** Every `@PgQuery` is prepared against a real Postgres at
   build; a type or nullability mismatch fails the build.
2. **No SQL from strings.** SQL exists only as compile-time constants.
3. **No query without a principal.** A connection can only be obtained with a tenant and an actor.
   A missing actor is a failure, never `'unknown'`.
4. **No PHI in the clear outside its owner.** Encrypted fields are bound to tenant, table, column
   and row. A PHI value has no printable form. Telemetry never captures parameters.
5. **No access without a record.** Writes and reads of marked data are recorded with who, what,
   when and why.
6. **No silent tampering.** The record is hash-chained and periodically sealed outside the database.
7. **No start on an unsafe database.** At start-up Monolith refuses to run if its role owns the
   tables, can bypass row-level security, or the logging settings would leak parameters.

## Building blocks

| Block | Purpose | State today |
|---|---|---|
| `monolith-wire` | Pure-Java protocol client: TLS, SCRAM, pipelining, binary format | New; design 02 |
| `monolith-core` | Principal scope, typed statements, transactions, failures, pool | New; design 01 |
| `monolith-codegen` | Records to DDL, readers, policies; build-time query check | Rebuild; design 03 |
| `monolith-vault` | Envelope encryption with a per-tenant key hierarchy, KMS providers, key destruction | Partly exists inside runtime |
| `monolith-ledger` | Hash-chained evidence log, read audit, sealing, verification | New |
| `monolith-queue` | Transactional queue | Rebuild; design 07 |
| `monolith-reactive` | Live views | Rebuild; design 08 |
| Helios adapter | Queue-driven agent runs; agent actions written to the ledger | New, in its own module |

## The ledger, because CounterSign depends on it

One append-only table per database, each entry carrying the hash of the previous one.

- **What goes in:** data writes and reads of marked records; document intake with the content hash
  of each PDF or image; every agent run (Helios session and run id, model id, prompt and skill
  versions, tool calls); every human decision; every signature.
- **Provenance:** a finding points at the entries it was derived from, so "which document, which
  agent run, which reviewer" is a query, not a reconstruction.
- **Custody:** originals are stored by content hash and never modified; each access is an entry.
- **Sign-off:** counsel's signature is a cryptographic signature over the hash of the finding and
  its evidence set, with the key held in a KMS.
- **Sealing:** the chain head is signed and written to write-once storage on a schedule, so the
  database owner cannot rewrite history unnoticed.
- **Deterministic guardrails:** rules such as "no finding is released without a counsel signature"
  are database constraints and Helios permission rules, not prompt text.
- **Model output is not reproducible.** The ledger records what the model was given and what it
  returned; it does not promise the same answer on a re-run.

## Milestones

Each has an exit criterion that a test or a published number can show.

| # | Milestone | Exit criterion |
|---|---|---|
| M0 | API reset | No `Arena` or `MemorySegment` in any public signature; typed `Result` failures keyed on Postgres error codes; the example app's insert is three lines |
| M1 | Transport spike | Done 2026-11-22: pure-Java wire client chosen |
| M2 | Wire client | Passes the existing integration suite; fuzzed decoder; pipelining on by default; published benchmark against pgjdbc and Vert.x |
| M3 | Build-time query check | A wrong column type or missed nullable column fails the build |
| M4 | Principal and policy hardening | Properties 3 and 7 enforced; policies use wrapped lookups; a test proves cross-tenant reads are impossible under the runtime role |
| M5 | Vault | Per-tenant key hierarchy, one KMS provider, rotation by re-wrap, destruction of a tenant key makes its data unreadable |
| M6 | Ledger | Hash chain, read audit, sealing, and a verifier that detects any edited or removed entry |
| M7 | Queue hardening | Attempt fence; throttled or disabled NOTIFY; randomized fault test with killed workers and connections shows no loss and no double settle |
| M8 | Helios adapter | An agent run survives a killed process and resumes; its actions appear in the ledger |
| M9 | Live views | Debounce and shared execution; fan-out benchmark published with the stated limit |
| M10 | Native image | One static binary of the example app; start-up time and memory measured and published |
| M11 | Evidence report | The build emits the policy, encryption and audit-coverage report an auditor asks for |

M0 and M1 come first. M3 to M7 can run in parallel after M2. M9 and M10 are last because no first
user is blocked on them.

## Open questions

1. Which of the two client projects starts first, and what does it need on its first day?
2. Which cloud and which KMS do the first users run on?
3. Does CounterSign's product ship before Monolith 1.0, and if so which milestones does it need?
4. Is the ledger a Monolith module, or its own project that Helios can also use without Monolith?
5. Counsel should confirm what makes an electronic record and a signature stand up for
   CounterSign's purposes (timestamps, signature type, retention and legal hold).
