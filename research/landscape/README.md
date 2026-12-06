# Monolith landscape study

2026-11-21. Scope: where Monolith 0.2.0 stands against what exists, for each of its five areas
(transport, typed SQL, queue, live queries, compliance), plus durable execution as the bridge to
Helios. "Postgres only" and "no JDBC" are treated as settled.

## Verdicts

| Area | Verdict | Biggest finding |
|---|---|---|
| API ergonomics | Furthest from the goal | The public API exposes libpq pointers; an insert takes about ten lines of plumbing |
| Transport | Open; decide with a spike | FFM pins carrier threads on every released JDK, and Monolith's own benchmark shows no speed gain over pgjdbc |
| Typed SQL | Good idea, unchecked | Queries are not validated against a schema at build time; nullability is declared by hand |
| Queue | Sound design, at parity on its best feature | One correctness hole (no attempt fence) and one scaling trap (a NOTIFY per inserted row) |
| Durable execution | Do not build an engine yet | DBOS shipped a Java SDK this year; its step-checkpoint model is the one to copy if a client needs it |
| Live queries | Sound for moderate fan-out only | Row-level security prevents sharing results between users, which caps scale |
| Compliance | Right primitives, four gaps an auditor would raise | In-process keys, no read audit, ciphertext not bound to its row, one key call per value once a KMS is added |

## How this was done

- I read Monolith's source and design notes at `d111e6a` (2026-06-07). Every statement about
  Monolith below comes from that reading.
- Five research agents read primary sources (repositories cloned today, official docs, regulation
  text). Their full reports, with a source for each claim, are the appendices in this folder.
- I confirmed that the DBOS Java and River Java repositories exist as described. I did not re-check
  the agents' other citations. Claims they could not confirm are marked UNVERIFIED in the appendices,
  and I repeat that mark here where a conclusion leans on one.
- Nothing was built or benchmarked. The transport question in particular needs a spike before a
  decision.

## 1. Monolith as it stands

- **Size:** about 6,800 lines of main Java over six modules. The annotation processor is 1,093
  lines and the libpq binding 570.
- **Public API leaks the transport.** `Queue.enqueue(MemorySegment conn, …)`,
  `Tx.tx(MemorySegment conn, …)` and `PgPool.lease()` hand callers the raw libpq connection pointer.
  Application code allocates an `Arena`, frees results with `Pg.clear(res)`, and leases and releases
  connections by hand (`examples/collab/.../TaskRepository.java`).
- **Errors are a `Result<T>` value**, not exceptions. Helios throws. If the two are to compose, one
  convention should win.
- **No GraalVM work exists.** There is no native-image metadata, and libpq is found by name at run
  time (`SymbolLookup.libraryLookup("pq")`).
- **Global state.** The field-encryption key provider is one static field (`PgCrypto.provider`), so
  one process cannot hold different keys per tenant.

The first point matters most. It is the largest gap against "ergonomic and beautiful", and it makes
every other decision expensive: any change of transport would break every caller. A Monolith-owned
connection type that hides `Arena` and `MemorySegment` is the first piece of work whatever else is
decided.

## 2. Transport: libpq through FFM, or the wire protocol in pure Java

Both options are "not JDBC". Appendix C has the sources.

**Facts**

- **Speed.** Monolith's transport note records the prepared FFM path at about 138 µs per point
  select against 133 µs for pgjdbc with HikariCP. The note itself says the case for FFM is not speed.
- **Pinning is permanent.** JDK 24 removed pinning for `synchronized` only. The JDK 25 and JDK 27
  documentation both say a virtual thread is pinned "when it runs a native method or a foreign
  function", and no JEP plans to change it. Monolith's synchronous query path therefore holds a
  carrier thread for each query in flight.
- **The escape exists but is unwired.** libpq has a documented non-blocking API and pipeline mode.
  Monolith already binds `PQsendQueryParams`, `PQconsumeInput` and `PQgetResult`, but nothing calls
  them and they are untested (roadmap item "async, non-pinning query dispatch").
- **GraalVM.** FFM is enabled by default from GraalVM 25 on Linux x64 and ARM, macOS ARM and Windows
  x64. Each downcall must be listed in reachability metadata. A fully static binary needs musl on
  Linux x64, and linking libpq into the image is UNVERIFIED.
- **GraalVM tracks JDK 25.** Its release calendar lists only 25.x lines through February 2027.
  Raising the JDK minimum above 25 would lose native image.
- **Other ecosystems.** Where a pure-language driver competes with a libpq wrapper, it matches or
  beats it (asyncpg against psycopg3, Postgres.js against pg-native). The gains come from pipelining
  and binary decoding, not from C parsing. These benchmarks are vendor-run.
- **What libpq gives for free.** Kerberos/GSS, OAuth (PG18), `require_auth`, multi-host failover with
  `target_session_attrs`, and protocol 3.2. The Vert.x client, the main pure-Java reference, throws
  on GSS and speaks protocol 3.0 only.
- **Prior art.** The agent found no substantial Java project that binds libpq through FFM.

**Reading**

The transport note argues that only libpq gives raw row bytes, which the TypeScript client reads in
the same layout. That argument was made against JDBC. A pure-Java protocol client receives the same
field bytes off the socket, so I expect it to keep that property. This is my understanding of the
protocol, to be confirmed in the spike.

| | Stay on libpq/FFM | Pure-Java protocol |
|---|---|---|
| Virtual threads | Needs the async path and a poller thread | Socket I/O unmounts with no extra work |
| Native image | Works, with metadata and a shared library to ship | Nothing native; static binary is simple |
| Crash risk | A lifecycle bug kills the JVM | Memory-safe |
| Auth and TLS | Complete, on OpenSSL | To be written on JSSE and JCA; GSS is the hard part |
| FIPS | OpenSSL's FIPS module, outside Java's control | The JCA provider the customer configures |
| Work | Wire and test the async path | Write startup, SCRAM, TLS, extended query, replication stream |

**Recommendation.** Do not decide yet. First hide the transport behind Monolith's own types
(section 1). Then spike both: the async libpq path with a poller, and a minimal pure-Java client
(startup, SCRAM, TLS, extended query in binary). Measure throughput, pinning under load and a
native-image build for each. My expectation is that pure Java fits the stated goals better, and that
the deciding question is whether your clients need Kerberos.

## 3. Typed SQL

Appendix C, part 2.

- **Monolith today.** A record carries its SQL in `@PgQuery`. The processor has no database
  connection, so the SQL is not checked against a schema at build time, the record's component types
  are trusted, and nullability is declared by hand with `@PgNull`. A mismatch appears at run time.
- **The bar.** Rust's sqlx `query!` checks each query against a live database at compile time, or
  against a committed cache when offline, and infers nullability from `NOT NULL`. sqlc does the same
  from schema files with weaker inference. jOOQ generates from a live schema or parsed DDL.
- **Known hard part everywhere:** nullability across joins. sqlx gets it wrong often enough to need
  override syntax.

**Recommendation.** Add a build-time check that prepares every `@PgQuery` against a real Postgres
(the CI database already exists) and compares the described columns with the record. Postgres
reports result column types and parameter types for a prepared statement, so this needs no SQL
parser. It is the single change that would make the "one declaration" promise trustworthy.

## 4. Queue

Appendix B compares eleven systems.

**Where Monolith is already strong**

- Enqueue inside the caller's transaction, and completion committed with the handler's writes. River
  offers the same; JobRunr sells it in its paid tier.
- Attempts counted at claim time, so a message that crashes its worker still dead-letters.
- All time comes from Postgres `now()`, so app-server clock skew cannot matter.

**Gaps found in the code**

1. **No attempt fence.** `markSucceeded`, `markPending` and `markDead` match on `id` only. A worker
   whose lease lapsed can settle a message that another worker has since reclaimed. pg-boss matches
   on id and attempt together.
2. **A NOTIFY for every inserted row.** The insert trigger calls `pg_notify` per row. NOTIFY takes a
   global lock at commit; one published incident traces three outages to it under tens of thousands
   of concurrent writers. pgmq throttles to one notification per 250 ms per queue, and River has a
   poll-only mode because PgBouncer transaction pooling breaks LISTEN altogether.
3. **Per-key ordering by sub-select.** The claim checks `NOT EXISTS (earlier pending message for this
   key)` for each candidate and sorts by `id`. graphile-worker measured a naive per-key design
   falling from 843 to about 40 jobs per second with 100,000 stuck jobs. Monolith's exact behaviour
   under a blocked key is unmeasured.
4. **Trace context is not stored.** The table has a `metadata` column and the design note says
   enqueue captures trace context, but the insert statement never writes it.
5. **No vacuum guidance.** Succeeded rows stay until `purgeSucceeded` runs. Oban publishes exact
   per-table autovacuum settings; a long-running transaction elsewhere in the database still defeats
   `SKIP LOCKED` queues (PlanetScale measured 383,000 dead tuples at 800 jobs per second).

**Competitors in Java:** db-scheduler (Apache-2.0, 10,000–12,000 executions per second published),
JobRunr (LGPL or commercial), and River's new Java 21 client on the same schema as its Go original.
None combines transactional enqueue with a typed data layer and compliance annotations.

**Recommendation.** Fix 1 and 2 before anyone runs this in production; both are small. Benchmark 3.
Recurring schedules and pause/resume can wait for a client need.

## 5. Durable execution, and the link to Helios

Appendix A.

| System | Model | Needs a server | Deploy story |
|---|---|---|---|
| Temporal | Replay code against a history | Yes | Version markers; a mismatch stalls the workflow |
| Restate | Replay against a journal | Yes (BSL licence) | Runs pinned to the deployment that started them |
| DBOS | Checkpoint each step's result in your Postgres | No | Patch markers, or drain old versions |
| Inngest | Steps memoised by name | Yes | No markers; new steps simply run |

- **DBOS has a Java SDK:** `dev.dbos:transact` 1.3.0, MIT, about a year old, 38,000 lines, built for
  Java 17 on JDBC. It uses dynamic proxies and Jackson, has no native-image metadata, and relies on a
  hosted control plane (Conductor) to recover work from a dead process.
- **Its one real exactly-once** is a step whose record commits in the same transaction as the
  application's writes. Monolith's queue already does this for message completion.
- **Published throughput:** about 1,000 steps per second per Postgres vCPU.

**What to copy if a client needs workflows:** a step table keyed by run and step name with one write
per step, the transactional step, an ownership check inside the checkpoint transaction, and a
recovery cap that ends in the dead-letter state. Monolith's leases already do the takeover that DBOS
hands to Conductor. Named steps suit agent loops better than positional ones, because the model
decides the order.

**What to decline:** history replay with determinism rules, any separate server, and proxy or
annotation interception.

**For Helios.** A Helios turn is already a checkpoint: the session store holds the conversation
after each whole turn. A durable agent run therefore needs no step table. It needs a queue message
that says "run session X", redelivered on a crash, plus the Helios primitives from the earlier
discussion (idempotent `send`, parked runs, continue an interrupted run). Monolith's queue design
note puts workflows out of scope today, and I would keep it that way until Light or another client
names a multi-step process that is not an agent run.

## 6. Live queries

Appendix D.

**The approach is defensible.** Re-running the query avoids the correctness burden of incremental
view maintenance, supports arbitrary SQL, and keeps row-level security as the one authority.
PostGraphile chose re-execution for the same reasons.

**Where it will hurt**

- **Row-level security prevents sharing.** Identical SQL under different users cannot share a
  result. Supabase, which checks each change per subscriber, publishes a ceiling of about 3,000–4,000
  messages per second with RLS at any instance size, against 32,000–50,000 without.
- **Hot rows.** One write to a row inside 10,000 users' queries means 10,000 executions.
- **Hasura rejected WAL tailing** for this job, citing slot cost and managed-database support, and
  chose polling with many subscribers batched into one SQL statement. It reports one million live
  queries at about 28% Postgres load. That trick needs authorization compiled into the SQL, not
  session-scoped RLS.
- **Replication slots.** A stalled consumer retains WAL without limit by default. Slots survive
  failover only on PostgreSQL 17 and later with extra configuration, and managed-service support is
  uneven (Aurora cannot decode from read replicas; Neon drops slots idle for about 40 hours).

**Specific to Monolith's code**

- A subscription is keyed by one string parameter.
- For a joined table, each change triggers a database lookup per rule to find affected parameters.
- There is no debounce or batching between a change and the listener call.
- The rule expects `REPLICA IDENTITY FULL`, which writes whole old rows to the WAL.

**Proven mitigations:** debounce per subscription (PostGraphile uses 500 ms), share one execution
among subscribers with the same query, parameters and auth context, collapse a large transaction to
one re-execution per subscription, and refresh everything after a slot gap (Monolith already does
this last one).

**Recommendation.** Position this as live views for enterprise applications with hundreds to a few
thousand subscribers, and say so. Add debounce and shared execution before any benchmark. It is not a
path to consumer-scale sync, and the study found no reason to chase that.

## 7. Compliance

Appendix E. This is engineering research, not legal advice.

**What the rules ask of a data layer**

- HIPAA's technical safeguards that a library can carry are per-user attribution, encryption, a
  record of activity, and integrity. NIST's guidance lists "accessing ePHI" in audit scope, so reads
  count.
- The stricter HIPAA Security Rule proposed in January 2025 (mandatory encryption, MFA) is **not
  final**. The federal agenda lists final action for July 2027.
- SOC 2 is evidence-driven. A revised criteria draft renumbers the controls for reports issued after
  2027, so do not hard-code criterion numbers in docs.
- Federal and some healthcare buyers require FIPS-validated cryptography. The JDK's default providers
  are not validated; a native image fixes its provider list at build time.

**Monolith against that, from the code**

| Already right | Gap |
|---|---|
| `FORCE ROW LEVEL SECURITY` on generated tables | No startup check that the runtime role is not the owner and lacks `BYPASSRLS` |
| Tenant and actor set with transaction-local `set_config(…, true)`, safe under PgBouncer | Policies read `current_setting` unwrapped; Supabase measured 179 ms falling to 9 ms from wrapping it in a sub-select |
| Envelope encryption, a fresh data key per value | With a KMS that is one KMS call per value; AWS, Tink and MongoDB all cache an intermediate key |
| Ciphertext bound to `table.column` | Not bound to the row or tenant, so a value can be swapped between two patients undetected |
| `KeyProvider` interface | Only an in-process provider, against HHS guidance to keep keys apart from data |
| Append-only audit table written by a hardened trigger | Writes only; the actor falls back to `'unknown'` instead of failing; the trail lives in the same database |
| Cipher obtained from the default JCA provider, so it is replaceable | No documented FIPS provider recipe, none for native image |

**The smallest set that lets an auditor say yes**

1. A KMS key provider with a cached, versioned intermediate key per tenant. That also gives rotation
   by re-wrapping and deletion by destroying a key.
2. Tenant and primary key added to the encryption context.
3. Read audit at the repository level (who, which record, when), exported to write-once storage.
4. RLS hardening: the startup check, wrapped lookups, and `security_invoker` on views.
5. A documented FIPS provider configuration.
6. Telemetry that never captures query parameters by default.

Commercial vendors in this space (Skyflow, Evervault, Aptible) sell scope reduction, a signed
business-associate agreement and key custody outside the application. A library offers none of
those. What it can do is make the customer's own evidence cheap to produce, and that is the honest
positioning.

## 8. Suggested order of work

1. **Hide the transport.** A Monolith-owned connection and transaction type, no `Arena` or
   `MemorySegment` in any public signature, and one decision on `Result` against exceptions.
2. **Transport spike.** Both options, measured, with a native-image build of each.
3. **Queue fixes.** The attempt fence and throttled or optional NOTIFY.
4. **Build-time SQL check** against a real Postgres.
5. **Compliance minimum**, items 1–4 above.
6. **Live queries:** debounce and shared execution, then a fan-out benchmark.
7. **Durable steps:** only when a client names the need.

## 9. Decisions needed

- **Kerberos.** Do any current or likely clients authenticate to Postgres with Kerberos/GSS? It is
  the main thing a pure-Java transport would lose.
- **Errors.** `Result<T>` or exceptions, across both Monolith and Helios.
- **Where clients run Postgres.** RDS, Aurora, Cloud SQL, Azure or self-hosted decides how much the
  replication-slot limits matter.
- **Live-query scale.** What is the largest number of concurrent subscribers a real client needs?
- **FIPS.** Is any client under FedRAMP or a contract that requires validated cryptography?

## Appendices

- `appendix-a-durable-execution.md`: DBOS, Temporal, Restate, Inngest, Hatchet
- `appendix-b-postgres-queues.md`: eleven Postgres queues and schedulers
- `appendix-c-transport-and-typed-sql.md`: pinning, GraalVM, clients, libpq, benchmarks, typed SQL
- `appendix-d-live-queries.md`: sync engines, post-mortems, replication-slot operations
- `appendix-e-compliance.md`: HIPAA, SOC 2, FIPS, field encryption, RLS, audit, observability
