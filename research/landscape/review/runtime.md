# Adversarial review: `monolith-runtime` (binding, pool, transactions, statements, codecs, migrator, routing)

Reviewed at `main` d111e6a. Scope: `Pg`, `PgPool`, `Tx`, `Prepared`, `PreparedCache`, `PgParam`, `PgCodec`,
`PgBridge`, `Result`, `Migrator`, `PgReplicaSet`, `ShardRouter`, `ConnectionSource`, `Observability`,
`MonolithEvent`, their tests, and the design pages `ffm-safety.md` and `transport.md`. Crypto, access, audit
and the WAL classes are out of scope.

File references are relative to `monolith-runtime/src/main/java/monolith/pg/runtime/` unless a path is given.

## How the evidence was produced

- **REPRODUCED** means a test in
  `/tmp/claude-1000/-home-dev-workspace/4aeae526-3b99-4092-be1e-8a91ce730241/scratchpad/rv-runtime/monolith-runtime/src/test/java/monolith/pg/runtime/it/ReviewReproIT.java`
  (worktree branch `review/runtime`, not committed) printed the quoted line. Server: PostgreSQL 18.7 in a
  throwaway container; client: host libpq5 16.15. All 21 repro tests ran; the full output is in
  `/tmp/claude-1000/-home-dev-workspace/4aeae526-3b99-4092-be1e-8a91ce730241/scratchpad/rv-run/out1.txt`.
- The tests were compiled with `javac` and run with the JUnit Platform launcher directly, not through Maven.
  `mvn -o -pl monolith-runtime -am test` cannot resolve the `monolith-codegen` annotation-processor path
  unless the artifact is installed in `~/.m2`, and I did not install into the shared repository. The
  existing test classes were therefore read, not re-run.
- **READ-ONLY** means the conclusion comes from reading the code and from libpq/PostgreSQL behaviour; it
  was not executed.

Severity counts: **6 critical, 10 high, 11 medium, 4 low** (31 defects).

---

## Defects

### Critical

#### D1. `Tx` reports a committed transaction when PostgreSQL rolled it back
- **Where:** `Tx.java:106-109`.
- **Scenario:** the work runs a statement that fails (unique violation), ignores or mishandles that
  `Result`, and returns `Result.success`. The transaction is in the aborted state. `Tx` sends `COMMIT`;
  PostgreSQL answers `PGRES_COMMAND_OK` with command tag `ROLLBACK`. `Pg.exec` only looks at the status, so
  `Tx` returns `Success` and emits `TransactionCommitted`. Nothing was written.
- **Evidence:** REPRODUCED, `txReportsCommitForAbortedTransaction`:
  `Tx result: Success value=saved; events=[TransactionCommitted[attempts=1]]; rows persisted: [0]`.
- **Rebuild must guarantee:** a transaction API returns success only when the server confirmed a commit.
  Check the command tag of `COMMIT` (or `PQtransactionStatus == PQTRANS_INERROR` before sending it) and
  return a typed "rolled back" failure otherwise.

#### D2. Nested `Tx.tx` (or `Tx.tx` on a connection already in a transaction) silently breaks atomicity
- **Where:** `Tx.java:94` (unconditional `BEGIN`), `Tx.java:106` (unconditional `COMMIT`).
- **Scenario:** outer work inserts row 1, calls a helper that itself uses `Tx.tx` on the same connection
  (inserts row 2), inserts row 3, then returns a failure. The inner `BEGIN` is only a server WARNING; the
  inner `COMMIT` commits the outer transaction; row 3 runs in autocommit; the outer `ROLLBACK` is a no-op.
  The caller receives `Failure` and all three rows are stored. The same happens for `Migrator.inTransaction`
  on a connection that is already in a transaction. A transaction-local tenant setting
  (`set_config(..., true)`, used by `PgSession`) is also dropped at the inner `COMMIT`, so the rest of the
  outer work runs without it.
- **Evidence:** REPRODUCED, `txNestedCommitsOuter`:
  `outer result: Failure[...] outer work fails, everything must roll back; rows persisted: [1,2,3]`.
- **Rebuild must guarantee:** a transaction is a typed scope, not a raw connection. Starting a transaction
  on a connection that is not idle either fails loudly or uses a savepoint; it never issues a second
  `BEGIN`/`COMMIT`.

#### D3. `PreparedCache` never invalidates; one `ALTER TABLE` breaks cached queries until the process restarts
- **Where:** `PreparedCache.java:42-59`; `PgPool.java:34-36,88-93` (reset keeps statements and treats the
  connection as healthy).
- **Scenario A (DDL):** `SELECT * FROM t WHERE id = $1` runs once on a pooled connection. A migration adds
  a column. Every later execution on that connection fails with `0A000 cached plan must not change result
  type`. The pool reset succeeds, so the connection is never replaced; the failure is permanent on every
  connection that had prepared the statement. The same applies to a changed column type.
- **Scenario B (statement gone):** any code on a leased connection runs `DISCARD ALL` or `DEALLOCATE ALL`.
  The client map still holds the name; every later execution fails with `26000` forever.
- **Evidence:** REPRODUCED, `preparedCacheAfterDdl`: three consecutive leases each print
  `Failure[sqlstate=0A000] execPrepared monolith_p3 failed (7): ERROR:  cached plan must not change result type`,
  `replacedCount=0`. REPRODUCED, `preparedCacheAfterDeallocate`: three consecutive leases each print
  `Failure[sqlstate=26000] ... prepared statement "monolith_p2" does not exist`.
- **Rebuild must guarantee:** on `0A000` and `26000` from a cached statement the cache entry is dropped,
  the statement is re-prepared, and the call is retried once when the connection is not inside a
  transaction. A rolling schema change must not need an application restart.

#### D4. A pool slot is lost for ever when the replacement connect fails during `release`
- **Where:** `PgPool.java:84-94`, `PgPool.java:57-61` (`open()` uses `getOrThrow`).
- **Scenario:** the database is unreachable (restart, failover, network cut). A caller releases its
  connection: the reset fails, the connection is finished, `open()` throws, and nothing is put back in the
  queue. `release` itself throws from the caller's `finally`, masking the original error. After every
  connection has been released once during the outage the pool is permanently empty; when the database
  returns, every `lease` times out with "pool exhausted". Only a restart recovers.
- **Evidence:** REPRODUCED, `poolSlotLostWhenReopenFails` (role set `NOLOGIN` to make the reconnect fail,
  then restored): `release during outage: THROWN RuntimeException: connect failed: ...` followed three
  times by `lease after the database is reachable again: Failure[...] pool exhausted, no connection
  available within PT0.5S`.
- **Rebuild must guarantee:** pool capacity is a count of permits, not a count of live sockets. A failed
  replacement returns the permit and the connection is opened lazily on the next lease. `release` never
  throws.

#### D5. `release` does not check ownership: a double release hands one `PGconn` to two threads
- **Where:** `PgPool.java:84-86` (`idle.add(reset(conn))`), no leased-set, no closed flag.
- **Scenario:** a connection is released twice (a `finally` plus an error handler is enough). If the queue
  has room, the same address is queued twice and two concurrent leases receive the same `PGconn`. libpq
  connections are not thread-safe: interleaved protocol traffic, results delivered to the wrong caller
  (cross-tenant data), or a native crash. The same applies to releasing a connection that belongs to
  another pool or was already finished (use-after-free in `PQexec`). The design page states "Connections
  are confined to one thread: the pool leases exclusively"; nothing enforces it.
- **Evidence:** REPRODUCED, `poolDoubleRelease`:
  `two concurrent leases share one PGconn: true (b still leased: true)`.
- **Rebuild must guarantee:** a lease is an owned handle that can be closed exactly once (idempotent
  close), and a native connection pointer is never reachable after its lease ends.

#### D6. Parameters are sent as binary without type OIDs: a Java type that does not match the column is silently reinterpreted
- **Where:** `PgParam.java:41-90`; `Pg.java:183-184` (`paramTypes` is `NULL`), `Pg.java:197-200`.
- **Scenario:** the server infers each parameter type from the SQL; the client picks the bytes from the
  Java type. When the two differ but the byte length is acceptable, the server stores or compares garbage
  without an error: `String "1234"` to an `int` column becomes 825373492; `Integer 1` to `real` becomes
  1e-45; `Integer 7` to `date` becomes 2000-01-08; a `Long` to `timestamptz` is read as microseconds; an
  8-character `String` compared with a `bigint` column runs and matches nothing. A `WHERE tenant_id = $1`
  with the wrong Java type returns the wrong rows or none. Only a length mismatch is loud (`Integer` to
  `bigint` fails with `08P01 insufficient data left in message`, which is itself an unhelpful error for the
  most common mistake).
- **Evidence:** REPRODUCED, `paramTypeConfusion`:
  `Success stored: [825373492 | 1e-45 | 2000-01-08 | 2000-01-02 00:00:00]`;
  `String "abcdefgh" compared to a bigint column: Success`;
  `Integer 5 compared to a bigint column: Failure[sqlstate=08P01]`.
- **Rebuild must guarantee:** every binary parameter carries its type OID (or the statement's parameter
  types are read with `PQdescribePrepared` and each value is checked or converted). A Java value whose type
  does not match the server's parameter type is a typed error before anything is sent.

### High

#### D7. `PreparedCache` is keyed by native address; a new connection can inherit a dead connection's statement names
- **Where:** `PreparedCache.java:32,50,63-65`. Only `PgPool` calls `forget`.
- **Scenario:** any connection closed with `Pg.finish` outside the pool (queue worker listen connection,
  invalidator admin connection, every test, any user code) leaves its map entry. `malloc` reuses the
  address for the next `PGconn`; the first cached query on the new connection is executed under a name that
  does not exist there and fails with `26000`, permanently (see D3). The static map also grows by one entry
  per such connection and is never trimmed.
- **Evidence:** REPRODUCED on the first attempt, `preparedCacheStaleOnAddressReuse`:
  `try 0: first=Success; new connection at the same address: Failure[sqlstate=26000] execPrepared
  monolith_p1 failed (7): ERROR:  prepared statement "monolith_p1" does not exist`.
- **Rebuild must guarantee:** statement cache state lives inside the connection object and dies with it.
  No process-wide map keyed by a pointer value.

#### D8. `PreparedCache` grows without bound on the client and the server
- **Where:** `PreparedCache.java:49-59`. The class comment claims names are "bounded".
- **Scenario:** one server-side statement per distinct SQL string per connection, never evicted, never
  deallocated, kept across leases by design. An application that builds SQL dynamically (variable `IN`
  lists, optional filters, any value concatenated into the text) accumulates statements and plans in every
  backend until the server runs out of memory.
- **Evidence:** READ-ONLY. There is no size limit, no eviction, and no `DEALLOCATE` anywhere in the module.
- **Rebuild must guarantee:** a per-connection LRU with a fixed maximum and a `DEALLOCATE` on eviction.

#### D9. `Pg.textColumn` and `Pg.textColumnParam` drop the SQLSTATE, so `Tx` does not retry conflicts raised through them
- **Where:** `Pg.java:285-289`, `Pg.java:317-321` (plain `Result.failure(String)`), compared with
  `Pg.java:159-162`.
- **Scenario:** a serializable transaction reads through `textColumn` and gets `40001`. `Tx` classifies by
  `PgSqlException` only, sees none, and returns the failure after one attempt.
- **Evidence:** REPRODUCED, `txDoesNotRetryTextColumnConflict`:
  `40001 raised through Pg.textColumn: attempts=1 result=Failure[sqlstate=-] textColumn failed: ERROR:  conflict`.
- **Rebuild must guarantee:** one error type for every server failure, built in one place, always carrying
  SQLSTATE and the structured diagnostic fields.

#### D10. An exception from the observer leaks a leased connection and can turn a committed transaction into a thrown exception
- **Where:** `PgPool.java:74-76` (emit after `poll`, before return); `Tx.java:82-88` (emit after commit);
  `Observability.java:42-44` (no isolation).
- **Scenario:** a metrics adapter throws once (for example a registry that is shutting down). In `lease`
  the connection has already left the queue and is never returned: one slot lost per event. In `Tx.tx` the
  transaction is already committed, but the caller sees an exception and may retry the work.
- **Evidence:** REPRODUCED, `observerExceptionLeaksLease` (pool of 1):
  `lease with a throwing observer: THROWN IllegalStateException: observer bug; next lease: Failure[...] pool exhausted`.
- **Rebuild must guarantee:** observer failures never change the outcome of the observed operation.

#### D11. `Migrator` has no lock: two instances starting together fail, and the loser fails before it reaches its own migration
- **Where:** `Migrator.java:210-216` (`CREATE TABLE IF NOT EXISTS` race), `Migrator.java:102-143`.
- **Scenario:** two application instances start and migrate at the same time. One fails with `23505` on
  `pg_type_typname_nsp_index` while creating the tracking tables, or later with "relation already exists"
  or a primary-key violation on `monolith_migrations`. The primary-key insert at the end of each
  transaction does prevent a double apply, so data stays correct, but a deployment that starts several
  replicas crashes all but one.
- **Evidence:** REPRODUCED, `migratorConcurrent`:
  `[Failure[sqlstate=23505] could not create the monolith_migrations tracking tables: ... duplicate key
  value violates unique constraint "pg_type_typname_nsp_index", Success]; rows from the migration: [1]`.
- **Rebuild must guarantee:** a session advisory lock (or `LOCK TABLE` on the tracking table) is held for
  the whole run; the waiting instance then sees the migrations as applied and returns success.

#### D12. `Migrator` silently skips every migration with version 0 or below
- **Where:** `Migrator.java:75-77,83-85`: `baseline` defaults to 0 and `m.version() <= baseline` is skipped
  without a problem entry. `Migration` has no validation.
- **Scenario:** a project numbers its first migration 0. `migrate` returns success with nothing applied,
  `status` reports no pending work and no problems, and the schema is never created.
- **Evidence:** REPRODUCED, `migratorSkipsVersionZero`:
  `migrate([version 0]) -> Outcome[appliedVersions=[], ...]; table created: [f]; status problems:
  Status[applied=[], pending=[], problems=[]]`.
- **Rebuild must guarantee:** versions are validated at construction (positive, unique within the list)
  and "no baseline" is not represented by a valid version number.

#### D13. NUL characters truncate SQL text and text parameters
- **Where:** `Pg.java:155,181,199,312` (`arena.allocateFrom(String)` passed as a C string).
- **Scenario:** a Java string that contains `\u0000` is cut at that point by libpq. SQL after the NUL is
  not executed and no error is raised. A text parameter `"EU\0-other-tenant"` is compared as `"EU"`, so a
  key built from untrusted input matches a different row than the application validated. `textColumnParam`
  is documented as the safe path for untrusted WAL values.
- **Evidence:** REPRODUCED, `nulTruncatesSqlAndParams`: `exec("SELECT 1\0 this is not sql"): Success`;
  `textColumnParam with key "EU\0-other-tenant": [EU]`.
- **Rebuild must guarantee:** any string that crosses to C as NUL-terminated is rejected if it contains
  NUL; values are sent with explicit lengths.

#### D14. `PgBridge.row` does not check the result shape: missing columns and out-of-range rows read as NULL, same-width types are interchangeable
- **Where:** `PgBridge.java:27-40`; `Pg.java:337-355` (libpq returns "is null" for an invalid row or column).
- **Scenario:** the query returns fewer columns than the generated reader expects (the SQL or table changed
  after code generation): the missing columns are reported as NULL instead of an error. A row index past the
  end yields a row of NULLs. A `float8` or `timestamptz` column read into an 8-byte `long` slot is accepted
  because only the width is compared; no column OID is checked anywhere.
- **Evidence:** REPRODUCED, `bridgeMissingColumnReadsAsNull`:
  `reader expects 2 columns, query returns 1: no error, null bitmap=10`;
  `row index past the end: no error, null bitmap=11`;
  `float8 column read through an 8-byte (long) slot: accepted, long value=4609434218613702656`.
- **Rebuild must guarantee:** once per result, the column count and each column's type OID and format are
  compared with the reader's declaration; a mismatch is a typed error.

#### D15. No timeout or cancellation anywhere; a connection that died while idle is handed out
- **Where:** `PgPool.java:64-82` (no validation on lease), `PgPool.java:102-112` (reset is an unbounded
  blocking round trip inside `release`), `Pg.java` (no `PQcancel`, no socket or statement timeout, no
  keepalive defaults, `connect_timeout` only if the caller writes it into the conninfo).
- **Scenario A:** the server restarts or an idle-session timeout fires. Every pooled connection is dead;
  each one fails one caller before the release path replaces it, so a pool of N produces N failed requests
  after every restart. The test suite documents this as expected ("heals a dead connection when it is
  released, not when it is leased", `FfmFaultIT`).
- **Scenario B:** the network drops packets without a reset. `PQexec` blocks indefinitely in a pinned
  carrier; `release` blocks the same way; `lease` waiters time out; nothing can interrupt the call.
- **Evidence:** A is REPRODUCED, `idleConnectionKilledIsHandedOut`: `first statement on a leased connection
  whose backend died while idle: Failure[sqlstate=] exec failed (7): server closed the connection
  unexpectedly`. B is READ-ONLY.
- **Rebuild must guarantee:** every blocking call has a deadline; a lease validates or ages out idle
  connections; a query can be cancelled; a connection whose call failed with a connection-class error is
  never returned to the idle set.

#### D16. `Tx` cannot express isolation, cannot report an unknown commit outcome, and leaves the transaction open when the work returns `null`
- **Where:** `Tx.java:94` (plain `BEGIN`; no isolation or read-only parameter although the class comment
  is about `SERIALIZABLE`), `Tx.java:106-109`, `Tx.java:97-103`.
- **Scenarios:** (a) the retry logic exists for serializable transactions, yet the only ways to get one are
  a manual `SET TRANSACTION` as the first statement of the work or a session default that the pool's
  `RESET ALL` removes on release. (b) The connection drops while `COMMIT` is in flight: the result is an
  ordinary `Failure` with an empty SQLSTATE, indistinguishable from "rolled back", although the commit may
  have been applied. (c) The work returns `null`: `NullPointerException` at `outcome.isSuccess()` outside
  the `try` that rolls back; the connection stays in a transaction.
- **Evidence:** (c) REPRODUCED, `txNullWorkLeavesTransactionOpen`: `THROWN NullPointerException ...;
  transactionStatus after (0 = idle): 2`. (a) and (b) READ-ONLY.
- **Rebuild must guarantee:** isolation level and read-only are parameters of the transaction; the outcome
  type has three states (committed, rolled back, unknown); every exit path, including a broken contract by
  the work, ends the transaction or poisons the connection.

### Medium

#### D17. The "errors are `Result` values" promise is broken throughout
Every place in scope where an exception is thrown although the signature or documentation promises a
`Result` (READ-ONLY unless marked):
- `Result.getOrThrow` (`Result.java:79-85`) throws a bare `RuntimeException`; callers cannot catch by type,
  and the SQLSTATE is one `getCause()` away.
- `Result.Failure.cause` is typed `Exception`, so a `Throwable` cannot be carried; `error` is a
  concatenated string that embeds the full SQL text (`Pg.java:161,206,254`).
- Every `Pg` method: `catch (Throwable t) { throw new RuntimeException(t); }` (for example `Pg.java:144,
  166,186`). This wraps `OutOfMemoryError` and `StackOverflowError` in `RuntimeException` and double-wraps
  the method's own exceptions (`Pg.java:471-474`, `486-491`, `505-519`).
- `Pg.listen` (`Pg.java:364-366`), `Pg.startReplication`, `Pg.getCopyData`, `Pg.sendCopyData`,
  `Pg.drainNotifications`: throw.
- `PgPool` constructor and `PgPool.release` (`open().getOrThrow()`, `idle.add` can throw
  `IllegalStateException: Queue full`): throw. See D4.
- `Tx.runOnce`: `BEGIN` uses `getOrThrow` (`Tx.java:94`), so a dead connection throws instead of returning
  a failure, and is not retried.
- `Migrator.inTransaction`: `BEGIN` and `COMMIT`/`ROLLBACK` use `getOrThrow` (`Migrator.java:201,203`);
  `readVersioned`/`readRepeatable` throw (`Migrator.java:238`). REPRODUCED, `migratorCommitFailureThrows`:
  a migration whose error surfaces at `COMMIT` gives `THROWN RuntimeException: exec failed (7): ERROR:
  duplicate key value violates unique constraint "rv_def_uq"` from a method that returns `Result<Outcome>`.
- `Migrator.migrate` calls `planned.getOrThrow()` after already matching the failure arm
  (`Migrator.java:117`): harmless, but shows the type is fought rather than used.
- `PgParam.encode`/`bind`: `IllegalArgumentException`, `NullPointerException`, `ClassCastException`.
- `PgCodec.decode*`: `UnsupportedOperationException`, `IllegalStateException`, `IllegalArgumentException`,
  `BufferUnderflowException`, `NegativeArraySizeException`.
- `PgBridge.row`: `IllegalStateException`.
- `ShardRouter.shardFor`: `IllegalArgumentException`; `byHash` on an empty map: `ArithmeticException` at
  first use.
- Generated `@PgQuery` code and `PgInvalidate.resolve` call `getOrThrow` on every query, so the main read
  path is exception-based.
- **Rebuild must guarantee:** pick one model. Either a sealed error type with structured fields (SQLSTATE,
  message, detail, constraint, whether the connection is still usable) used everywhere, or typed
  exceptions everywhere. Not a string plus an optional untyped cause plus unchecked throws.

#### D18. Pool lifecycle: `close` ignores leased connections, a closed pool still accepts `release`, a failed constructor leaks
- **Where:** `PgPool.java:49-55,84-86,128-135`.
- **Scenario:** `close` finishes only idle connections. A connection released afterwards is reset and
  queued in the dead pool and never finished (socket and backend leak). `lease` after `close` waits the
  full timeout and reports "exhausted". If the Nth `open()` in the constructor fails, the N-1 open
  connections are leaked. `ArrayBlockingQueue` is created without fairness, so a waiter can be overtaken
  indefinitely.
- **Evidence:** READ-ONLY.
- **Rebuild must guarantee:** a closed state; release after close finishes the connection; lease after
  close fails at once with a distinct error; constructor failure closes what it opened; FIFO waiters.

#### D19. Session state that survives the pool reset
- **Where:** `PgPool.java:34-36`.
- **Verified clean** (REPRODUCED, `sessionStateAcrossLease`, same physical connection): `SET ROLE`, a custom
  setting (`app.tenant_id`), `search_path`, `statement_timeout`, temp tables, advisory locks and `LISTEN`
  are all gone after release. The reset is sound for those, and no tenant setting crossed leases.
- **What does survive:** (a) notifications already received by libpq for the previous lessee are delivered
  to the next one (`notifications queued for previous lessee, drained by next=1`); (b) statements the
  previous lessee prepared by hand, including any constants in them (`user prepared statement
  survives=[tenant-A secret]`); (c) by design, every `PreparedCache` statement.
- **Rebuild must guarantee:** an explicit, tested list of what a lease may inherit. Drain the notification
  queue on release; deallocate statements the cache does not own.

#### D20. `Object...` binding spreads `String[]` and `UUID[]`; a `List` with a null element throws
- **Where:** `PgParam.java:41,84-86,116-130`; the same signature on `Prepared.execute` and generated
  `run(...)`.
- **Scenario:** `Prepared.execute(new String[] {"a", "b"})` binds two text parameters, not one `text[]`,
  although `String[]` and `UUID[]` are documented as supported array types. The project's own test avoids
  the trap with a comment ("an Object[] would be spread by the Object... varargs", `ParamSurfaceIT`).
  `List.of`-style input with a null after the first element throws `NullPointerException` for `Integer` and
  `Long` lists; an empty list is rejected.
- **Evidence:** REPRODUCED, `varargsSpreadsObjectArrays`:
  `bind(arena, new String[]{"a","b"}) parameter count: 2; bind(arena, new int[]{1,2}) parameter count: 1`;
  `THROWN NullPointerException: Cannot invoke "java.lang.Integer.intValue()"`.
- **Rebuild must guarantee:** parameters are bound through typed methods or a typed parameter list, never
  an `Object...` whose meaning depends on the static type of the argument.

#### D21. Array decoding handles only one-dimensional arrays without NULLs for `int4[]`/`int8[]`, and does not check element type or length
- **Where:** `PgCodec.java:151-166,177-192,214-231,252-267`.
- **Scenario:** an `int[]` column that contains a NULL element cannot be read
  (`IllegalStateException: int4[] element length -1`); a two-dimensional `int[]` fails with a misleading
  message; a two-dimensional `text[]` fails with `BufferUnderflowException`; `decodeUuidArray` never checks
  that an element is 16 bytes; no decoder checks the element OID; the lower bound is discarded.
- **Evidence:** REPRODUCED, `arraysFromServer` (the four outputs quoted above; `'[5:6]={7,8}'` decodes to
  `[7, 8]`, the bounds are lost).
- **Rebuild must guarantee:** decoders validate dimensions, element OID and element length, and represent
  NULL elements or reject them with a typed error naming the column.

#### D22. Value-range gaps in the scalar codecs
- **Where:** `PgParam.java:76-80,132-134`; `PgCodec.java:48-99,101-119`.
- **Scenario:** `LocalDate` is narrowed with `(int)` and the microsecond computation multiplies without
  overflow checks, so `LocalDate.MAX`, `Instant.MAX` and similar wrap to an arbitrary valid date instead of
  failing; `infinity`/`-infinity` timestamps and dates decode as ordinary values wherever they are read;
  `numeric` `NaN`/`Infinity` throw `UnsupportedOperationException` on read (REPRODUCED,
  `numericAgainstServer`); `encodeNumeric` goes through `toPlainString`, so `new BigDecimal("1E+1000000000")`
  from untrusted input allocates gigabytes; weight and digit count are narrowed to `short` without a check.
  A `LocalDateTime` bound to a `timestamptz` column is silently treated as UTC (see D6).
- **Evidence:** READ-ONLY apart from the NaN case. For ordinary values the numeric codec is correct: 17
  values round-tripped through the server with no mismatch (`values that disagree with the server: []`).
- **Rebuild must guarantee:** exact arithmetic (`Math.multiplyExact`, range checks) and explicit handling
  of the special values each type has.

#### D23. Client encoding is assumed to be UTF-8 and never set
- **Where:** `Pg.java:134-145` (connect), `Pg.java:564-567` (`cstr`), `PgParam.java:64`.
- **Scenario:** libpq's `client_encoding` defaults to the database encoding. Against a `LATIN1` or
  `SQL_ASCII` database (or with `PGCLIENTENCODING` set in the environment) every non-ASCII string is
  decoded and encoded wrongly, with no error for reads.
- **Evidence:** READ-ONLY. No `client_encoding` in the module; no check of `PQclientEncoding`.
- **Rebuild must guarantee:** the connection sets and verifies `client_encoding=UTF8` at connect.

#### D24. No notice receiver: server notices and warnings go to the JVM's stderr and are invisible to the code
- **Where:** `Pg.java` (no `PQsetNoticeReceiver`).
- **Scenario:** libpq's default notice processor writes to file descriptor 2. The warning that would reveal
  D2 ("there is already a transaction in progress") and D1's companion ("there is no transaction in
  progress") are printed to stderr outside any logging framework and cannot be acted on. Invalid
  row/column indexes (D14) are reported the same way.
- **Evidence:** the repro run's stderr contains 24 raw `NOTICE:`/`WARNING:` lines from libpq.
- **Rebuild must guarantee:** notices are captured per connection and surfaced as events; a warning on
  `BEGIN`/`COMMIT`/`ROLLBACK` is treated as an error by the transaction layer.

#### D25. `ShardRouter.byHash` is plain modulo: adding a shard re-homes most tenants
- **Where:** `ShardRouter.java:31-34`.
- **Scenario:** the route is `hashCode() mod shardCount` over the sorted keys. Going from 3 to 4 shards
  leaves a tenant in place only when `h mod 12` is 0, 1 or 2, so about 75% of tenants are routed to a shard
  that does not hold their data, and their new writes land there. Nothing in the class or its documentation
  warns of this, and there is no check that a tenant's data lives where it is routed. An empty map fails
  with `ArithmeticException` at the first `shardFor`, not at construction; a null tenant is a
  `NullPointerException`.
- **Evidence:** READ-ONLY (arithmetic).
- **Rebuild must guarantee:** either an explicit tenant-to-shard directory, or a documented fixed shard
  count with consistent hashing; validation at construction.

#### D26. `PgReplicaSet` is a round-robin list with no health, role or lag handling
- **Where:** `PgReplicaSet.java:21-49`.
- **Scenario:** a dead replica keeps receiving every Nth read and each of those fails; nothing verifies
  that the "primary" is not in recovery after a failover; read-your-writes is left to a document
  (`docs/SCALING.md`) with no helper in code (no LSN capture, no wait). `close` stops at the first source
  whose `close` throws, leaving the rest open.
- **Evidence:** READ-ONLY.
- **Rebuild must guarantee:** if replica routing is in scope, it needs health exclusion, a role check
  (`pg_is_in_recovery()`), and an LSN-based read-your-writes primitive. Otherwise leave it out.

#### D27. Other `Migrator` gaps
- **Where and scenario (READ-ONLY):**
  - `status` is documented as "without applying anything" but creates the tracking tables
    (`Migrator.java:70`), so it fails on a read-only connection and writes on a dry run.
  - Every migration is wrapped in `BEGIN`/`COMMIT` (`Migrator.java:199-205`), so
    `CREATE INDEX CONCURRENTLY`, `VACUUM` and `ALTER TYPE ... ADD VALUE` (older servers) can never be
    migrations; there is no opt-out. A migration that contains its own `COMMIT` ends the wrapper early and
    is then applied partially without detection.
  - A migration recorded in the database but missing from the supplied list is not reported.
  - Duplicate versions in the list are found only when the second insert fails, after the first has been
    applied; the existing test asserts this behaviour (`rejectsDuplicateVersionCleanly`).
  - Rows are read as `name || '|' || checksum` and split at the first bar (`Migrator.java:229-231`): a
    repeatable whose name contains `|` never matches and is re-applied on every run.
  - Table names are unqualified, so the tracking tables follow `search_path`; a different path on the next
    run finds no history and re-applies everything.
  - The checksum is CRC32 of the raw text, so a line-ending change on checkout reports "modified after it
    was applied". An SQL text that is empty or only comments fails with an empty error message
    (`PGRES_EMPTY_QUERY`).
- **Rebuild must guarantee:** validation of the whole list before any change; schema-qualified tracking
  table read with typed columns; an explicit non-transactional migration kind; a run-wide lock (D11).

### Low

#### D28. Failure messages embed full SQL and server detail
`Pg.java:161,206,254,288,320` put the complete SQL text into the error string, and PostgreSQL's message can
contain row values (`Key (email)=(...) already exists`). These strings flow into `RuntimeException`
messages and logs. Structured fields with a redaction policy are needed. READ-ONLY.

#### D29. A NULL `PGresult` loses the reason
`Pg.java:154-163` and siblings never test the result pointer. libpq tolerates NULL (`PQresultStatus(NULL)`
is `PGRES_FATAL_ERROR`, `PQclear(NULL)` is a no-op), so there is no crash, but the message is empty and
`PQerrorMessage(conn)`, which holds the real reason, is never read on these paths. `textColumn` also turns a
SQL NULL into `""` and a zero-column result into a list of Java nulls. READ-ONLY.

#### D30. Retry loop details
`Tx.java:77`: linear backoff without jitter; `parkNanos` returns early on interrupt and the loop re-runs
the work without checking the interrupt flag. Side effects of the work outside the database are re-run on
each attempt; this is inherent to the design but is not stated in the API documentation. READ-ONLY.

#### D31. The design pages overstate what the code does
- `transport.md` describes "a zero-copy binary reader over the raw libpq tuple bytes" and "zero-copy
  reads". The read path copies every cell twice: `Pg.getbytes` copies libpq memory into a `byte[]`
  (`Pg.java:353`), and `PgBridge.row` copies those arrays into a second `byte[]` (`PgBridge.java:27-65`),
  with an array of arrays allocated per row. Copying is also the reason there is no use-after-`PQclear`
  hazard in the read path; the safety and the claim cannot both hold.
- `ffm-safety.md` says the design is "sound by construction" and that connections "are confined to one
  thread". Confinement is a convention with no enforcement (D5), and a connection handle is a bare pointer
  that stays usable after `PQfinish`.
- `ffm-safety.md` says every success path clears its result. That holds for the call sites in this module
  and the generated query code (`finally`), but several callers in other modules clear inside `.map`
  lambdas without `finally`; that is the other reviewers' scope and is only noted here.
- `PgPool`'s class comment says "proven under 128-way concurrent load". No test in the repository uses 128;
  `FfmStressIT` uses 32 workers on a pool of 32.
- `Pg.class` is excluded from the JaCoCo gate (`pom.xml:200`), so the "100% line and branch" claim does not
  include the FFM binding, the one file where a mistake is a JVM crash.

---

## Worth keeping

1. **Session reset as an explicit statement list rather than `DISCARD ALL`**, with the rollback skipped
   when `PQtransactionStatus` is idle (`PgPool.java:34-36,102-112`). Verified: role, custom settings,
   `search_path`, temp tables, advisory locks and listens are cleared. Keep the idea; add notification
   draining and ownership of prepared statements.
2. **The reset result, not `PQstatus`, decides whether a connection is reusable** (`PgPool.java:96-101`).
   Correct instinct: a failed reset means discard.
3. **Copy out of `PGresult` before `PQclear`** (`Pg.getbytes`). It removes the whole use-after-free class
   from the read path. Keep it and stop calling it zero-copy, or build a scoped zero-copy reader with a
   real lifetime.
4. **One confined `Arena` per call for parameters**, relying on libpq copying during the synchronous call.
   Simple and correct.
5. **SQLSTATE-based classification** (`PgSqlException`, `Tx.RETRYABLE` with `40001` and `40P01`) instead of
   message matching. Extend it to every path (D9) and to the full diagnostic field set.
6. **Retrying the whole unit of work, including a failure raised only at `COMMIT`** (`Tx.java:104-109`).
7. **Forward-only migrations with a checksum, an out-of-order check, repeatables and a baseline**; one
   transaction per migration with the history row inserted in the same transaction, which is what kept the
   concurrent run in D11 from applying twice.
8. **Parameterised `textColumnParam` for untrusted keys** and the test that pins it
   (`invalidationResolveBindsKeysSafely`), once D13 is closed.
9. **`PgBridge`'s loud failure on a fixed-width mismatch.** Extend the same idea to column count and OIDs.
10. **`ConnectionSource` as the seam** for pools and routers, including `dedicatedConninfo()` so a
    long-lived listener does not hold a pool slot.
11. **The sealed `MonolithEvent` set with a no-op fast path** (`Observability.enabled()`), once emission is
    isolated from the observed operation (D10).
12. **libpq discovery order** (system property, environment variable, known paths, loader) with an
    actionable error message (`Pg.java:45-64`).
13. **The numeric codec.** It agreed with the server for all 17 values tried, including negative scale and
    leading or trailing zero groups.

---

## Test cases to carry over

Each line is a behaviour for the new specifications' checklists; the source test is named for reference.

Pool
- A lease times out with a distinct failure when the pool is exhausted (`RuntimeIT.poolTimesOutWhenExhausted`).
- An interrupted lease returns a failure and preserves the interrupt flag (`poolInterruptedLeaseFails`; the
  flag is not asserted today).
- Releasing mid-transaction rolls back and the connection is reusable (`releaseRollsBackAnOpenTransaction`).
- A connection whose backend died is replaced on release (`poolReplacesADeadBackend`).
- A failed rollback on a dead backend discards the connection (`poolDiscardsWhenRollbackFails`).
- A temp table does not survive a checkout while a cached statement does
  (`PreparedCacheIT.survivesAPoolCheckout`).
- Under repeated backend kills no read returns another row's data and the pool recovers
  (`FfmFaultIT.survivesRepeatedBackendKills`), with the tolerance tightened (see below).

Transactions
- Commit returns the work's value (`TxIT.commitsAndReturnsValue`).
- An application failure rolls back (`rollsBackOnApplicationFailure`).
- A thrown exception rolls back, propagates the same instance, and leaves the connection idle
  (`rollsBackWhenWorkThrows`).
- `40001` is retried and then succeeds; a non-transient error is not retried; the attempt limit is honoured
  (`retriesSerializationFailureThenSucceeds`, `doesNotRetryNonTransient`, `stopsAfterMaxAttempts`).
- A failure raised only at `COMMIT` is surfaced and nothing persists (`surfacesCommitFailure`).
- Events: committed, retried then committed, rolled back with SQLSTATE, rolled back without SQLSTATE
  (`ObservabilityIT`).

Statements and parameters
- Prepared once, reused, one server-side statement (`PreparedCacheIT.preparesOnceAndReuses`).
- A parse failure is a failure and nothing is cached (`propagatesAPrepareFailure`).
- An execution error carries its SQLSTATE (`PreparedIT.executeCarriesSqlState`).
- `int[]`, `List<Integer>`, `List<UUID>` with `= ANY($1)`; a Java enum to a PostgreSQL enum
  (`ParamSurfaceIT`).
- A hostile key is data, not SQL; a value with a quote resolves (`RuntimeIT.invalidationResolveBindsKeysSafely`).
- NULL columns read back as null through a generated reader (`readsBinaryRowsIncludingNulls`).
- A fixed-width mismatch fails loudly (`bridgeRejectsFixedWidthMismatch`).
- The numeric value list in `PgCodecTest.Numeric` and the NaN/Infinity rejection, re-pointed at the server.
- Array round trips including empty arrays and NULL elements for `text[]` and `uuid[]`
  (`PgCodecTest.Arrays`).
- Empty or all-null `List` is rejected with a message that names the fix (`PgParamTest`).

Migrator
- Applied in version order regardless of list order; re-run applies nothing; an edited migration is
  rejected; an older-than-latest migration is rejected; a failing migration rolls back and stops the run;
  repeatables re-run only on change; a failing repeatable records nothing; baseline skips at or below and
  applies above; a second baseline at the same version is rejected; a clear error when the tracking table
  cannot be created (`MigratorIT`, all of these).

New cases from this review (each is a defect above and has a ready repro in `ReviewReproIT`)
- Commit on an aborted transaction is reported as a rollback (D1).
- Nested transaction use (D2).
- Cached statement after `ALTER TABLE`, after `DEALLOCATE ALL`, and on a new connection (D3, D7).
- Release while the database is unreachable, then recovery (D4).
- Double release and release of a foreign connection (D5).
- Java type that does not match the parameter type, per type pair (D6).
- Session-state matrix across leases: role, custom setting, `search_path`, timeout, temp table, advisory
  lock, `LISTEN`, pending notifications, hand-prepared statements (D19).
- Conflict raised through every query entry point is retried (D9).
- Throwing observer (D10).
- Two migrators at once; version 0; error at `COMMIT` (D11, D12, D17).
- NUL in SQL and in a text parameter (D13).
- Result with fewer columns, a row index past the end, and a same-width different type (D14).
- Backend killed while idle (D15).
- Arrays with NULL elements, two dimensions, non-default lower bound (D21).

---

## Tests that prove little

Tests that would still pass with the code under test broken:

- `PgCodecTest.Numeric.roundTripsThroughBinary`, and every array and jsonb round trip in `PgCodecTest`:
  encode then decode with the same class. A symmetric mistake (wrong weight, wrong byte order, wrong OID)
  passes. Nothing compares the bytes with the server's `*_send`/`*_recv`. No numeric, jsonb, bool, int2,
  float, bytea or temporal value is ever sent to or read from PostgreSQL by any test in the module.
- `PgParamTest.temporalTypesUsePostgresEpochs`: asserts only `length == 8` for `LocalDateTime`, `Instant`
  and `OffsetDateTime`, and the all-zero case for date and time. A wrong epoch, unit or sign passes.
- `RuntimeIT.failedConnectIsAFailure`: titled "no native leak"; asserts only that 200 connects fail.
  Removing `PQfinish` from the failure path passes. It also hard-codes `host=localhost` without the port
  from `MONOLITH_TEST_CONNINFO`, so against a database on another port it exercises "connection refused",
  not "database does not exist".
- `RuntimeIT.sqlErrorsBecomeFailures`: `isFailure()` only; no SQLSTATE, no message, no check that the
  connection is still usable.
- `RuntimeIT.poolLeasesAndReleases`: lease, release, `replacedCount == 0`. Passes with the reset removed.
- `ObservabilityIT.emitsConnectionLeased`: `waitNanos() >= 0`.
- `ObservabilityTest.eventsExposeTheirFields`: record accessors. `defaultIsNoopAndDisabled` and
  `resetRestoresNoop` call `emit` with no observable assertion.
- `PgAsyncSurfaceTest`: reflects on method modifiers.
- `TxTest`: validates the `Retry` record only.
- `ShardRouterTest.byHashRoutesEachTenantToOneShardDeterministically`: passes if every tenant maps to one
  shard; nothing about distribution or stability when the shard set changes.
- `PgReplicaSetTest`: getters and a counter over fakes; no failure behaviour exists to test.
- `MigratorIT.statusReportsPendingWithoutApplying`: asserts that the pending table was not created, and so
  misses that `status` created the tracking tables.
- `MigratorIT.rejectsDuplicateVersionCleanly`: asserts the partial apply (first migration committed) as the
  desired outcome.
- `FfmStressIT`: the pool is sized to the worker count on purpose, so lease contention, fairness and
  timeouts are never exercised; the only assertion beyond row equality is `ops > 1000`. It cannot detect a
  use-after-free because every read is copied.
- `FfmFaultIT`: a successful query that returns zero rows for an id that exists is counted as "tolerated",
  and so is any `RuntimeException`; only a wrong non-empty row counts as corruption. `ok > 100` and
  `replacedCount > 0` are the progress assertions. The released-during-outage path (D4) is never reached
  because the server stays up.
- `TxIT` retry tests raise `40001` from a `DO` block. No test has two sessions conflict, no test covers a
  `40001` raised at `COMMIT` (the documented reason for the retry-at-commit code), and none covers `40P01`.
- Every `*IT` class skips itself through `assumeTrue(available)` when the database is not reachable. Only
  `RequireDatabaseIT` under the CI profile turns that into a failure.

What the 100% line and branch gate does not prove:

- It excludes `Pg.class` (`pom.xml:200`), the whole FFM binding.
- The critical defects (D1 to D6) all sit in classes that pass the 100% gate. Coverage shows
  that a line ran, not that the state after it was checked: `PgPool.release` is covered while double
  release, release during an outage and release after close are untested; `Tx.runOnce` is covered while the
  command tag of `COMMIT` is never inspected; `PreparedCache.prepareOn` is covered while no test changes
  the schema.
- Nothing is tested with two sessions interacting, with a schema change between calls, with a type other
  than uuid, text, int or bigint on the wire, or with a database that is down.
