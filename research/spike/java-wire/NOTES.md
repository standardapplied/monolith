# Arm B `java-wire` — notes

Built 2026-11-22. PostgreSQL protocol 3.0 written directly on `java.nio` sockets, blocking I/O on
virtual threads, JDK only. The pgjdbc + HikariCP baseline sits behind the same interface.

## What was built

```
wire/      zero dependencies (JDK only; JUnit in test scope)
  spike.api    Result (sealed Ok/Err), DbError, Param (sealed, each carries its OID), Row,
               RowMapper, Session, Database, ConnInfo        <- the interface both backends share
  spike.wire   PgConnection (protocol), Scram, WireDatabase (pool + transaction scope)
  spike.bench  Bench (runner, JSON, probe), Workloads, Checks, FieldCrypto, Histogram
baseline/  spike.jdbc.JdbcDatabase: pgjdbc + HikariCP, loaded by name when --arm jdbc
run.sh     build + bench        native.sh  GraalVM native image of the wire arm
```

`Workloads`, `Checks`, the driver loop, latency recording and JSON output are written once against
`Database`/`Session`; `--arm java-wire|jdbc` only picks the implementation.

Wire client features: startup + ParameterStatus + BackendKeyData; trust and SCRAM-SHA-256;
extended protocol with binary parameters (OIDs sent in Parse) and binary results; named prepared
statements cached per connection (Parse + Describe once, column OIDs kept and checked by every
getter); ErrorResponse then ReadyForQuery handled so the connection stays usable; transaction
status tracked from every ReadyForQuery; FATAL error followed by EOF reported as the error.

Pipelining, as built:
- `queryMany`: N Bind/Execute, one Sync, one write, then read everything (used by `multi20`).
  Outside a transaction that is one implicit transaction: all or nothing.
- `queryIndependently` (wire only): N × (Bind/Execute/Sync) queued before any read; each request
  fails alone (checked: 4 queued, the third divides by zero, the other three return rows).
- Transaction scope: `BEGIN` and `set_config('app.tenant', $1, true)` are not sent on their own;
  they ride in front of the first statement. `update` is 3 round trips, `regulated` is 5
  (pgjdbc: 3 and 6; pgjdbc also piggybacks BEGIN).

### Lines of code (`wc -l`, main code only)

| Part | Lines |
|---|---|
| `spike.wire` (PgConnection 901, Scram 137, WireDatabase 112, ProtocolException 12) | **1,162** |
| `spike.api` (shared interface and value types) | 215 |
| Wire client including the API it implements | **1,377** |
| `spike.bench` (runner, workloads, checks, crypto, histogram; shared by both backends) | 1,007 |
| Baseline `JdbcDatabase` | 267 |
| Tests (not main) | 183 |

### Dependencies

- Wire client and bench: none. JDK modules used: `java.base`, `jdk.jfr` (probe only).
- Test scope: `org.junit.jupiter:junit-jupiter:6.0.2`.
- Baseline: `org.postgresql:postgresql:42.7.13` (+ `org.checkerframework:checker-qual:3.55.1`),
  `com.zaxxer:HikariCP:6.3.0` (+ `org.slf4j:slf4j-api:1.7.36`; no binding, so it logs nothing and
  prints a three-line SLF4J notice on stderr).
- Build plugins: compiler 3.15.0, surefire 3.5.4, jar 3.5.0, dependency 3.10.0.

### Baseline settings

pgjdbc: only URL (`jdbc:postgresql://host:port/db`), user, password. Everything else default,
which means: `prepareThreshold=5` (a statement is server-prepared and switches to binary transfer
on its 5th use per connection), `preparedStatementCacheQueries=256`, `binaryTransfer=true`,
`autosave=never`, `tcpNoDelay=true`, `sslmode=prefer` (one refused SSLRequest per connect),
`stringtype` unspecified (text parameters go as varchar). HikariCP: `maximumPoolSize=--pool`, the
rest default (`minimumIdle` = pool size, `connectionTimeout` 30 s, `autoCommit` true). Tasks are the
same virtual threads. `$n` placeholders are rewritten to `?`. `multi20` is 20 sequential
`executeQuery` calls on one connection.

## Verification

- `./run.sh --check` passes: 34 checks on `java-wire`, 18 on `jdbc` (the other 16 exercise wire
  protocol behaviour directly). SPIKE.md checks: point/multi20 against a full-table read; 640
  concurrent `regulated` requests; every tenant's ledger gapless and every hash recomputed
  (62,018 entries after the smoke runs); 200 sampled `ssn` values decrypt with their own row id and
  fail with a swapped one.
- Also checked: division by zero / duplicate key / syntax error → `Err` with SQLSTATE, session and
  pool still usable; failed transaction rolled back; tenant visible inside the transaction and absent after
  it; int8, non-ASCII text, 1 MiB bytea (forces buffer growth), uuid,
  NULL round-trip; wrong getter type, wrong parameter type and wrong parameter count are `Err`;
  5,000 statements before one Sync; a backend killed with `pg_terminate_backend` gives
  `Err(57P01)` and a connection marked broken.
- **SCRAM**: second container `postgres:18` with `POSTGRES_PASSWORD` and
  `POSTGRES_HOST_AUTH_METHOD=scram-sha-256` (pg_hba `host all all all scram-sha-256`, verifier
  `SCRAM-SHA-256$…` confirmed in `pg_authid`), port 5462. Right password: setup + all 34 checks
  pass. Wrong password: `Err(28P01)`. No password: refused client-side. Unit test reproduces the
  RFC 7677 exchange byte for byte and refuses a forged server signature and a foreign nonce. The
  client insists on a verified server signature before accepting AuthenticationOk.
- Unit tests (7): the SCRAM vectors; a scripted fake server; a column length past the message end
  and a negative message length → protocol error; the stream cut at every byte offset; 3,000
  seeded random 1–3 byte corruptions. Rule: always a `Result`, never an exception or a hang.
  It found nothing, which says little: it is one script, not a fuzzer.

## Smoke runs (NOT the benchmark)

5 s, concurrency 16, pool 16, while the other arms were building: load average was ~40 on 4 cores.
These prove the runner works and nothing else; the same `jdbc update` run gave 10,136 and then
4,412 rps minutes apart.

| Workload | java-wire rps / p50 µs | jdbc rps / p50 µs | java-wire native rps / p50 µs |
|---|---|---|---|
| point | 24,906 / 418 | 24,730 / 432 | 33,957 / 367 |
| multi20 | 11,552 / 959 | 1,271 / 12,255 | 17,193 / 746 |
| update | 5,064 / 2,785 (later 4,879, 4,601) | 10,136 (later 4,412, 4,120) | — |
| regulated | 4,938 / 2,654 | 3,855 / 3,473 | 4,552 / 3,162 |

The only difference large enough to survive that noise is `multi20` (one round trip against 20).

Probe smoke (`point`, concurrency 512, 4 s): java-wire 31.7k rps, probe max 3.4 ms; jdbc 29.0k rps,
probe max 2.2 ms. `jdk.VirtualThreadPinned` events: 5–8 (wire), 15 (jdbc). In the wire arm none came
from socket I/O: they were one-time class-initialisation waits (`sun.nio.ch.Poller`, an AQS node)
and "Freeze or preempt failed". The runner prints each distinct pinned stack on stderr.

Read the final latency numbers with this in mind: the wire pool is strictly first come, first
served (fair semaphore); HikariCP is not. At 512 tasks on 16 connections the smoke run showed wire
p50 15 ms / max 31 ms and jdbc p50 0.4 ms / p99.9 1.7 s / max 3.7 s at similar throughput. That is
queueing policy, not transport speed.

## Row decoding: copies and allocations

Read path: `SocketChannel.read` into one **direct** `ByteBuffer` per connection, so the kernel
copies straight into the buffer the decoder reads (a heap buffer or `Socket.getInputStream` would
add a JDK-internal direct→heap copy).

| Value | Copies after the kernel's | Allocation |
|---|---|---|
| int4, int8 | 0 (`getInt`/`getLong` at an absolute offset) | none |
| uuid | 0 | one `UUID` |
| bytea | 1 (buffer → `byte[]`) | the `byte[]` |
| text | 2 (buffer → reused scratch `byte[]` → `String`) | the `String` and its array |

Per row the client allocates nothing: `Row` is a flyweight over the read buffer, with reused
offset/length arrays, valid only during the mapper call. What exists per row is what the mapper
returns (`World`, 2 ints) and its slot in the result list (`one` reuses a per-connection list).
Per `point` request: one `Param.Int4`, the varargs array, one capturing lambda, `World`,
`Result.Ok`. No per-message objects, no `byte[]`. When a message straddles the end of the buffer
the unread tail is moved once (`compact`). Writes go straight into a direct buffer; a text
parameter costs one `getBytes`. The text path could lose a copy with a heap buffer, at the price of
one more copy for everything else.

## Sharing one connection between virtual threads

Not built; possible, with limits. The protocol answers strictly in request order, so:
a writer lock appends `Bind/Execute/Sync` per request and puts a waiter on a FIFO; one reader
(a virtual thread per connection) hands each run of messages up to `ReadyForQuery` to the head
waiter. `queryIndependently` already proves the wire side. Limits:
- only single-statement, autocommit requests; a transaction (and `set_config(..., true)`) needs
  the connection to itself;
- the zero-copy `Row` does not survive: either mappers run on the reader thread (one slow mapper
  stalls everyone) or each response is copied once to hand over;
- head-of-line blocking; one death fails every queued request; CancelRequest cannot say which
  request it hits; a first-use Parse has to join the same queue; the queue needs a bound.
Estimate 250–350 more lines and the hardest concurrency in the client. It buys fewer connections
and fewer syscalls per request; it also removes the write-write deadlock below, because someone is
always reading.

## Production concerns

- **Pipeline deadlock (measured).** One thread writes the whole pipeline before reading. 100,000
  pipelined selects worked (297 ms); 400,000 hung forever: server blocked writing results, client
  blocked writing requests. The client now refuses more than 10,000 statements per call, which is
  a guard, not a fix (wide rows hit it sooner). The fix is a concurrent reader.
- **Connection dies mid-pipeline.** Any `IOException`/EOF marks the connection broken, closes it,
  returns `Err(IO)` for the exchange; the pool opens a replacement on the next borrow. Nothing is
  retried. With one Sync the batch is atomic, but if the failure comes after Sync was written the
  client cannot know whether it committed (same as any in-flight COMMIT). With a Sync per request
  an unknown prefix may have committed. Callers need idempotency or reconciliation.
- **No timeouts at all** (connect, read, statement, pool wait). A half-open TCP connection parks
  its virtual thread until keepalive fires. Fix: a watchdog that closes the channel (that unblocks
  the reader with `AsynchronousCloseException`), plus `SO_KEEPALIVE`.
- **Cancellation.** Not implemented; pid and secret are kept. It is a second connection that
  sends 16 bytes (length 16, code 80877102, pid, secret) and closes. Inherently racy; ambiguous
  under pipelining. Protocol 3.2 (PG 18) has longer keys; this client asks for 3.0.
- **TLS.** Out of scope, and the largest missing piece. SSLRequest (8 bytes) → `S`/`N`, then
  either (a) `SSLSocket` layered on a `Socket`: little code, virtual-thread friendly, but
  heap-array I/O, so the direct-buffer path changes; or (b) `SSLEngine` over the `SocketChannel`:
  keeps the direct buffers, costs ~250 lines of a state machine that is easy to get subtly wrong.
  Must reject bytes buffered after the `S` (plaintext injection), verify the host name, and offer
  PG 17 direct TLS with ALPN. Virtual threads do not pin on socket I/O on JDK 25 (JFR result
  above); `SSLSocket` uses `ReentrantLock`, and `synchronized` no longer pins since JDK 24.
- **SCRAM channel binding.** Not done: the client sends `n,,`. `SCRAM-SHA-256-PLUS` with
  `tls-server-end-point` needs only the server certificate hash, ~40 lines once TLS exists; then
  send `y,,` when the server does not offer PLUS, to detect a downgrade. No SASLprep: non-ASCII
  passwords may fail. Iteration counts below 4,096 or above 10,000,000 are refused; a hostile
  server can still buy several CPU-seconds per connect at the top of that range.
- **Auth not done:** md5, cleartext, GSS/SSPI, certificate. The client refuses them, so a server
  cannot downgrade it to cleartext.
- **Statement cache.** Unbounded, keyed by SQL text, never invalidated. After DDL the server
  answers `cached plan must not change result type` (0A000) until reconnect. Named statements do
  not work through PgBouncer transaction pooling before 1.21.
- **Memory.** Bounds-checked Java: a malformed message can cost an exception or CPU, not memory
  corruption. Buffers grow only as bytes actually arrive (a lying length field cannot make the
  client allocate 256 MiB up front), are capped at 256 MiB per message, and never shrink.
- **Failover:** none (one host, no `target_session_attrs`, no retry).
- **AAD encoding** is the plain concatenation the spec asks for (`tenant || "patient" || "ssn" ||
  16 uuid bytes`); without length prefixes it is ambiguous and should not ship. `--check` only
  verifies rows written by this arm; run `--setup` before another arm writes to the same database.
  The AES key comes from `SPIKE_KEY_HEX`, else a fixed public spike-only key.

### What a security reviewer would want fuzzed

`readMessage`/`fill` (length field, compaction and growth arithmetic); `WireRow.bind` (column
count and lengths); `serverError`, `cStringEnd`, `rowDescription`, `parameterDescription`,
`commandRows`; the authentication state machine (message order, SASL mechanism list, skipping the
server signature, downgrade); `Scram.clientFinal`/`verifyServerFinal` (attribute parsing, base64,
iteration count); the exchange state machine under unexpected message types (desynchronisation is
the realistic bug class: one missed ReadyForQuery hands the next caller someone else's rows);
`reserve` with very large parameters (int overflow near 2 GiB); `ConnInfo.parse`.

### Missing compared with a production client

TLS and channel binding; other auth methods; every timeout; cancel; COPY; LISTEN/NOTIFY delivery;
simple-query protocol; portals with row limits (large results stream through the mapper but still
collect into a list); types beyond int4/int8/text/bytea/uuid (numeric, timestamps, bool, floats,
json, arrays) and text-format fallback; statement cache eviction and invalidation; savepoints,
isolation levels, read-only; multi-host and failover; conninfo quoting, URIs, service and password
files, Unix sockets; pool lifetime, idle eviction, validation, leak detection, metrics; notices
surfaced to the caller; protocol 3.2; shrinking buffers; tracing.

## Native image

`ghcr.io/graalvm/native-image-community:25`, wire arm only (no reflection config needed; the
baseline is looked up by name and is simply absent).

- `--static --libc=musl`: **failed** in 2 s: `Default native-compiler executable
  'x86_64-linux-musl-gcc' not found via environment variable PATH`. The image ships no musl
  toolchain; not pursued.
- `--static-nolibc`: **built** in 36 s, first attempt. 17,178,184 bytes (17.2 MB), links only
  glibc. All 34 checks pass, SCRAM works, virtual threads work. JFR is not in the image, so the
  probe reports `pinned_events: -1`.
- Start-up to first successful query (`--ping`: process start, connect, one point select, exit;
  wall time of the whole process, 5 runs): **6.6–9.4 ms** native, against 72–97 ms on the JVM
  (wire arm) and ~330 ms for the JDBC baseline on the JVM.
- Peak RSS in the smoke runs: 62–64 MB native, 109–250 MB JVM (default heap sizing).

## Effort, honestly

About 20 minutes of wall-clock from empty directory to green checks, native image and SCRAM,
written by an AI agent in one pass; the comparable figure is the iteration count, not the minutes.

- Compile errors: 0. Both modules compiled first time.
- First `--check` against PostgreSQL: all green on the first run, trust and SCRAM.
- Build-and-fix iterations after that: **6** (minutes below are approximate).
  1. Pool `open` connected `poolSize` connections and dropped them. Caught rereading before the
     first compile. 1 minute.
  2. Baseline: `commit()` after a swallowed error returns normally on pgjdbc (the server answers
     COMMIT with ROLLBACK); the wire client reports an `Err`. Left the baseline alone and made
     that check wire-only. 2 minutes.
  3. Baseline row getters allocated a lambda per call; rewritten so the baseline is not
     handicapped. Self-review, not a failure.
  4. Killed backend: the prepare path lost the server's FATAL message and reported a bare EOF.
     Found by the `pg_terminate_backend` check. 3 minutes.
  5. Read buffer grew to the declared message length before any byte arrived (a hostile server
     could force 256 MiB per connection). Found while writing the corruption test. 3 minutes.
  6. Pipeline deadlock, found by deliberately looking for it; depth guard added. 5 minutes, plus
     5 more because the killed experiment left a backend stuck in `ClientWrite` holding a lock on
     `world` (podman's port proxy kept the socket open), which blocked the next `--setup`'s DROP.
- Where the time went: ~70% writing `PgConnection` and thinking through the read loop; ~15% the
  shared runner/checks; ~15% the six items above. Native image: 2 attempts, 1 minute.
- What made it go smoothly: the protocol is small, regular and well documented, and the server is
  an exact oracle. What that hides: everything listed under "Missing" is where real drivers spend
  their years, and none of the hard cases (TLS, timeouts, shared connections) were attempted.

## Hardest parts

1. Keeping the response state machine in step on every error path: an error mid-pipeline, a
   mapper that throws, an error inside the piggybacked `BEGIN` prefix, FATAL then EOF. Each must
   still drain to the right ReadyForQuery or kill the connection; there is no third option.
2. Blocking pipelining without a concurrent reader: correct for small batches, a deadlock for large
   ones, and nothing in the API tells the caller where the line is.
3. Buffer management for zero-copy decoding: absolute offsets that survive compaction and growth,
   and bounds checks against the message end rather than the buffer end.
