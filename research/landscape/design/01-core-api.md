# Design 01: core API (database, principal, statements, transactions, failures, pool)

2026-11-22. Status: all seven decisions in section 11 accepted by Uday on 2026-11-22 as recommended
(the signed context still subject to spike S1). Specs not yet written.

Inputs: `../review/README.md` (requirements 1 to 7, 22, 23, 27), `../review/runtime.md` (D1 to D31),
`../review/security.md` (H1, H2, M6, M7), `../PLAN.md` (properties 1 to 5 and 7), and the spike
(`~/workspace/monolith-spike/java-wire/NOTES.md`).

This document covers what an application programmer touches. The protocol client underneath is in
`02-wire-client.md`. The build-time query check, the vault, the ledger, the migrator, the queue and
live views each get their own document later; where this one depends on them it says what it needs.

## 1. What using it looks like

```java
interface Patients {
  @Sql("SELECT id, tenant, name, ssn FROM patient WHERE id = $1")
  Query<Patient> byId(UUID id);

  @Sql("SELECT id, tenant, name, ssn FROM patient WHERE name ILIKE $1 ORDER BY name LIMIT $2")
  Query<List<Patient>> search(String pattern, int limit);

  @Sql("INSERT INTO patient (id, tenant, name, ssn) VALUES ($1, $2, $3, $4)")
  Query<Affected> insert(Patient patient);
}

@Table("patient") @Audited
record Patient(UUID id, @Tenant String tenant, String name, @Encrypted String ssn) {}

Patients patients = new PatientsSql();                    // generated, stateless, no reflection
Database db = Monolith.open(config).orElseThrow();        // start-up checks run here
Principal nurse = Principal.of(tenant, actor);

Result<Patient> one = db.as(nurse).run(patients.byId(id));

Result<Receipt> saved = db.as(nurse).tx(tx -> {
  tx.get(patients.insert(patient));
  var stored = tx.get(patients.byId(patient.id()));
  return Result.ok(new Receipt(stored.id()));
});

switch (saved) {
  case Ok(var receipt)                       -> respond(receipt);
  case Err(UniqueViolation(var constraint))  -> conflict(constraint);
  case Err(NotFound n)                       -> notFound();
  case Err(CommitUnknown u)                  -> reconcile(id);
  case Err(var other)                        -> fail(other);
}
```

There is no connection object, no `Arena`, no `MemorySegment`, no SQL string at a call site, and no
way to run a statement without a principal.

## 2. Rules the API enforces

| Rule | How it is enforced | Closes |
|---|---|---|
| SQL exists only as an annotation constant | `Query` values come only from generated classes. Each generated statement has an id and a SHA-256 of its text in a build manifest. At start-up the runtime loads the manifest and refuses to prepare any statement that is not in it. | Property 2 |
| Every statement was checked against a real schema | The manifest is written only by the build-time check (`03`, to be written). No manifest, no start. | Property 1 |
| Every statement runs as a principal | The only way to execute is `db.as(principal)`. | Property 3 |
| Parameters are typed | A parameter is a method argument. The generator binds each one with the type OID the server reported at build time. There is no `Object...` anywhere. | Req 1, D6, D20 |
| A result is reconciled before a row is read | At prepare, the server's row description is compared with the OIDs the reader was generated for. | Req 2, D14 |
| A transaction handle cannot be nested or leaked | `Tx` exists only inside the `tx` lambda, is confined to the calling thread, and is dead when the lambda returns. | Req 4, D2 |
| Operational failures are values | Every public method that touches the database returns `Result`. | D17 |

**Dynamic SQL is not supported, on purpose.** Optional filters are written as
`($1::text IS NULL OR region = $1)`; variable lists as `= ANY($1)`. A team that needs a query builder
is not the audience.

**What throws.** Programming errors only: a null argument, a `Tx` used after its scope or from another
thread, `orElseThrow` on an `Err`. An exception thrown by the work lambda rolls the transaction back
and is rethrown as the same instance.

## 3. Types

```java
sealed interface Result<T> permits Ok, Err { map, flatMap, orElse, orElseThrow }
record Ok<T>(T value) implements Result<T> {}
record Err<T>(Failure failure) implements Result<T> {}

final class Query<T> {}                 // statement id + bound parameters + row reader; a value
record Affected(long rows) {}

sealed interface Principal permits User, System {}
record User(TenantId tenant, ActorId actor) {}      // TenantId and ActorId reject blank and NUL
record System(String name) {}                       // no tenant; sees only tables that opt in
```

Return shapes a `@Sql` method may declare: `Query<R>` (one row), `Query<List<R>>`, `Query<Affected>`.
`R` is a record, or a single supported scalar. For `Query<R>`, no row is a `NotFound` failure and a
second row is a `TooManyRows` failure, never a silent truncation. `tx.get` therefore aborts on a
missing row; code where absence is normal uses `tx.run` and branches, or asks for a list.

`Optional` is not used anywhere in the API (Uday, 2026-11-22). A nullable column or parameter is a
plain type marked with Monolith's `@Nullable`; not-null is the default. The build check and the
reader enforce it (design 03).

### Failures

```java
sealed interface Failure permits
    UniqueViolation, ForeignKeyViolation, NotNullViolation, CheckViolation,   // 23xxx
    SerializationConflict, Deadlock,                                          // 40001, 40P01
    PermissionDenied, ServerError,                                            // 42501, any other SQLSTATE
    NotFound, TooManyRows,
    SchemaMismatch,          // result shape or parameter type no longer matches the build
    ConnectionLost,          // nothing of this unit of work was committed
    CommitUnknown,           // the connection died while COMMIT was in flight
    TimedOut, Cancelled, PoolExhausted, Closed, ProtocolViolation,
    AppFailure {}            // non-sealed; the application's own failures roll a transaction back
```

Every server failure is built in one place from the protocol's structured fields: SQLSTATE, schema,
table, column, constraint, data type. The server's message and detail text can contain row values
(`Key (email)=(a@b.c) already exists`), so they are held in a field with no `toString`, reachable
only through `failure.unsafeServerText()`. Nothing in Monolith logs it, stores it or returns it over
HTTP. SQL text never appears in a failure; the statement id does. (Req 27, D9, D28, M6.)

## 4. Transactions

```java
db.as(p).run(query)                                   // one statement, one round trip
db.as(p).tx(work)                                     // read committed, read-write
db.as(p).tx(TxOptions.serializable().readOnly(), work)

interface Tx {
  <T> Result<T> run(Query<T> q);
  <T> T get(Query<T> q);                              // value, or ends the transaction with q's failure
  <T> Result<List<T>> all(List<Query<T>> qs);         // pipelined: one round trip
  <T> Result<T> savepoint(Function<Tx, Result<T>> work);
}
```

- **Three outcomes.** `Ok` only when the server's command tag for the commit is `COMMIT`. If the
  server answered `ROLLBACK` (the transaction had already failed), the result is the failure that
  aborted it. If the connection died after the commit was sent, the result is `CommitUnknown`. (Req 3,
  D1, D16.)
- **`get` is the ergonomic path.** Java has no `?` operator. `get` returns the value or stops the
  work with a private, stackless signal that `tx` turns into the `Err`. If user code swallows the
  signal, the transaction is already marked failed and can only roll back. `run` remains for code
  that wants to branch on a failure.
- **Nesting.** Opening `db.as(..).tx` while a transaction is open on the same thread returns
  `Err(Closed)` with a clear reason, detected with a `ScopedValue`. Partial rollback is
  `tx.savepoint`. Nothing ever sends a second `BEGIN`.
- **Retry.** `SerializationConflict` and `Deadlock` re-run the whole work, three attempts by default,
  exponential backoff with jitter, stopping on interrupt. The work must therefore be safe to re-run;
  the Javadoc says so in its first line. `TxOptions.noRetry()` turns it off.
- **Round trips.** `BEGIN`, the principal context and the statement timeout ride in front of the
  first statement; for `db.as(p).run(q)` the `COMMIT` rides behind it. A single statement costs one
  round trip, a transaction of N statements costs N + 1. The spike measured this shape.
- **Isolation and read-only** are options of the transaction, sent in `BEGIN`.

## 5. Principal context in the database

Requirement 22 says the role that runs application queries must not be able to choose its tenant.
In 0.2.0 any expression could call `set_config('app.tenant', ...)` (H1), and a reused connection could
keep a previous value (H2).

Proposed mechanism, a signed context:

1. When the pool opens a connection it generates 32 random bytes and calls `monolith.bind(key)`. The
   function is `SECURITY DEFINER`, owned by a `monolith_guard` role, and stores the key in a table
   only that role can read, keyed by backend pid and backend start time. A second `bind` on the same
   backend fails.
2. Each transaction's prefix sets one transaction-local setting to
   `tenant | actor | HMAC-SHA-256(key, tenant | actor)`.
3. Policies call `(SELECT monolith.tenant())` and `(SELECT monolith.actor())`. These verify the MAC
   with the stored key, once per statement, and **raise** when the context is missing or invalid.

What this buys: SQL running on the connection cannot mint a context for another tenant, because it
cannot read the key; a missing context is an error on every connection, new or reused (Req 23); and
audit attribution comes from a verified value, never `'unknown'`.

What it does not buy: anyone holding the application role's password can bind their own key. The
application is the authority on who the user is; the database can only refuse values the application
did not issue.

**This needs a spike before it becomes a spec** (S1): the H1 and H2 repro tests must fail against
it, and the `regulated` workload must lose less than 5% throughput.

### Roles and start-up checks

Four roles, created by the migrator: `owner` (owns tables, runs migrations, never used at run time),
`app` (runs queries), `monolith_guard` (owns the context functions and key table), `stream`
(replication, used only by live views; Req 26).

`Monolith.open` returns `Err` if any of these hold (Property 7, M7):

- the role is a superuser, has `BYPASSRLS` or `REPLICATION`, or owns a table it can query;
- `log_parameter_max_length` or `log_parameter_max_length_on_error` would write parameters to the log;
- the connection is not TLS with a verified host name, unless the config names a loopback or Unix
  socket exception;
- `client_encoding` is not `UTF8` (D23), the server is older than the minimum version, or the server
  is in recovery when a primary was asked for;
- the statement manifest is absent, or a manifest statement no longer prepares against this schema.

## 6. Pool

- Capacity is a fair semaphore of permits, not a set of sockets. A connection is opened lazily under
  a permit; a failed open returns the permit. Nothing in release can throw. (Req 5, D4.)
- A lease is an internal object that closes exactly once; the application never sees it. (D5.)
- A connection that failed with a connection-class error, or whose reset failed, is closed, never
  reused. An idle connection is checked before use and replaced without the caller seeing a failure.
  Connections have a jittered maximum lifetime. (D15.)
- Waiters are FIFO with a deadline. After `close`, a lease fails at once with `Closed`, and `close`
  waits a bounded time for work in flight. (D18.)
- **Session reset.** 0.2.0's explicit reset list was verified sound and is kept, with two additions:
  drain pending notifications and deallocate statements the cache does not own (D19). The reset is
  pipelined in front of the next lease's first statement, so it costs no round trip. Its cost is
  measured in the wire benchmark; the budget is 3% on the point select.
- Observers receive a sealed set of events that never carry parameters or row values. An exception
  from an observer is caught and counted; it cannot change the outcome of the operation (D10).

Configuration is a typed record: host, port, database, user, a password supplier (for rotating
credentials), TLS settings, pool size, and four deadlines (connect, lease, statement, idle). There is
no conninfo string and no URL parser.

## 7. Deliberately left out

- Replica routing and shard routing (D25, D26). 0.2.0's versions were unsafe and no first user needs
  them.
- Reactive or `CompletableFuture` variants. Virtual threads are the concurrency model.
- A public connection type, a public pool type, raw SQL execution, text-format results.
- JDBC interop, by standing decision.

## 8. Layout

One repository. `monolith-wire` is internal (JPMS qualified exports only). `monolith-core` holds
everything in this document and depends on `monolith-wire` alone. Both have zero dependencies outside
the JDK. `module-info.java` in each, so internals cannot be reached even by reflection.

## 9. Exit criteria

1. No `Arena`, `MemorySegment`, or connection handle in any exported signature (an ArchUnit rule).
2. Every "New cases from this review" line in `runtime.md` for D1 to D6, D9, D10, D14 to D20 exists as
   a test that fails when the guard is removed. Mutation testing on `monolith-core` has no surviving
   mutant in transaction, pool or failure-mapping code.
3. The H1 and H2 repro tests fail against the signed context.
4. The example insert is three lines, and the example compiles to a native image and runs.
5. No class is excluded from coverage.

## 10. Work breakdown (each becomes one spec)

| # | Spec | Depends on |
|---|---|---|
| A1 | `Result`, `Failure`, SQLSTATE mapping, redaction of server text | none |
| A2 | `Principal`, `TenantId`, `ActorId`, typed `Config` | none |
| A3 | Pool: permits, lazy open, lease, reset, lifetime, close | W1 to W3 (wire) |
| A4 | `Query`, statement manifest, runtime refusal of unknown statements | W2 |
| A5 | `Tx`: outcomes, `get`, savepoints, retry, nesting guard, piggybacked prefix | A1, A3, A4 |
| A6 | Spike S1 then spec: signed principal context, roles, start-up checks | A5 |
| A7 | Events and observer isolation | A3, A5 |
| A8 | Example app and native-image check | A5 |

The `@Sql` generator itself belongs to design 03 (build-time check); A4 fixes the contract it
generates against. Until 03 lands, tests use hand-written `Query` fixtures registered in a test
manifest.

## 11. Decisions for Uday

1. **Queries move from `@PgQuery` on a record to `@Sql` on interface methods.** This is what makes
   parameters typed. The record stays as the row type. Recommended.
2. **`tx.get` (value or abort) alongside `tx.run` (Result).** Recommended; it is what makes the code
   short without giving up `Result` at the boundary.
3. **Signed principal context**, subject to spike S1. The alternative is to rely on "no SQL from
   strings" alone and accept that requirement 22 is met by the client, not by the database.
4. **Default retry on serialization conflict and deadlock.** Recommended on, three attempts.
5. **No dynamic SQL at all in 1.0.** Recommended.
6. **Repository:** rebuild in `standardapplied/monolith` on `main`, with the prototype kept on a
   `prototype-0.2` branch and the next version numbered `1.0.0-alpha.1`. Recommended.
7. **Minimum PostgreSQL version: 17.** It matches the Cloud SQL recommendation and gives direct TLS
   and failover slots.
