# Design 02: wire client (`monolith-wire`)

2026-11-22. Status: Uday accepted PostgreSQL 17 minimum and TLS 1.3 only on 2026-11-22. Decisions 1 to 4
in section 12 stand as recommended unless he says otherwise. Specs not yet written.

Inputs: the spike arm (`~/workspace/monolith-spike/java-wire`, 1,162 lines, results in
`../../monolith-spike/RESULTS.md`), its `NOTES.md` list of what is missing, and
`../review/runtime.md` (D3, D6 to D8, D13 to D15, D21 to D24).

`monolith-wire` speaks PostgreSQL protocol 3 on JDK sockets. It is internal: only `monolith-core`,
and later the queue and live-view modules, may use it. It has no dependencies. The spike proved the
approach; this document is about everything the spike skipped.

## 1. Fixed choices

| Choice | Reason |
|---|---|
| Blocking I/O on virtual threads | The spike saw no pinning from socket I/O on JDK 25 and matched libpq. No selector loop, no callbacks. |
| Extended query protocol only | The simple-query message accepts several statements in one string, which is the injection path. The ordinary connection cannot send it. |
| Binary format for every parameter and result | One codec per type, no text parsing, and it is what the spike measured. |
| Parameter OIDs always sent in `Parse` | Req 1. The server rejects a mismatch instead of reinterpreting bytes (D6). |
| Strings carry explicit lengths; a NUL in SQL, an identifier or a text value is refused before sending | D13. |
| `client_encoding=UTF8` sent at start-up and verified from `ParameterStatus` | D23. |
| JCA for all cryptography | A FIPS provider can be configured without code changes. |

## 2. Connection state machine

One invariant, taken from the hardest part of the spike: **every exchange ends in exactly one of two
states: drained to its `ReadyForQuery`, or the connection is closed.** One method owns the read loop
for every kind of exchange, so an error in the middle of a pipeline, a row mapper that throws, an
error inside the piggybacked `BEGIN`, and a `FATAL` followed by end of stream all leave through the
same two exits. A missed `ReadyForQuery` would hand the next caller someone else's rows; the fault
tests in section 9 exist to catch that.

Asynchronous messages (`NoticeResponse`, `ParameterStatus`, `NotificationResponse`) are handled in
the same loop at any point. Notices become events; a warning in reply to `BEGIN`, `COMMIT` or
`ROLLBACK` is treated as a failure (D24).

## 3. Start-up, TLS and authentication

- **Protocol version.** Ask for 3.2 (PostgreSQL 18, longer cancel keys) and accept the server's
  negotiation down to 3.0.
- **TLS.** On by default with host-name verification, TLS 1.3 minimum. Both forms are supported:
  PostgreSQL 17's direct TLS with ALPN `postgresql`, and the older `SSLRequest` exchange, where any
  byte buffered after the server's `S` closes the connection (plaintext injection). Plaintext is
  allowed only for loopback and Unix sockets, and only when the config says so; this is the path a
  cloud connector sidecar uses.
- **TLS implementation.** Start with `SSLSocket` behind a two-method transport interface (read into a
  buffer, write from a buffer). It is the JDK's own state machine and little code. Measure. Move to
  `SSLEngine` over the channel only if TLS costs more than 5% beyond the cipher itself.
- **Authentication.** SCRAM-SHA-256 and SCRAM-SHA-256-PLUS with `tls-server-end-point` channel
  binding. Over TLS the client requires PLUS when the server offers it and signals `y,,` when it does
  not, so a downgrade is detected. SASLprep is applied to passwords. The server signature is verified
  before `AuthenticationOk` is accepted. Iteration counts outside 4,096 to 1,000,000 are refused.
  md5 is refused. Client certificates are supported through the TLS config.
- **Open point.** Cloud SQL's IAM database authentication is believed to send an access token as a
  cleartext password inside TLS. If the cloud decision makes that the login path, cleartext password
  over verified TLS has to be allowed for it and nothing else. To be verified against a real
  instance before the auth spec is written.
- The password comes from a supplier and is asked for at every connect, so rotated credentials work
  without a restart.

## 4. Statements

- The cache lives inside the connection object and dies with it (D7). It is an LRU with a fixed
  size, 256 by default, keyed by the manifest's statement id. Eviction sends `Close` (D8).
- `Parse` and `Describe` happen once per statement per connection. The parameter description and row
  description are compared with what the generated code expects; a difference is `SchemaMismatch`
  before any row is read (Req 2, D14).
- On `0A000` (cached plan must not change result type) or `26000` (statement does not exist) the
  entry is dropped and the statement is prepared again. Outside a transaction the call is retried
  once. Inside one the transaction has already failed and the result is a retryable failure, so the
  transaction retry in the core re-runs the work (Req 6, D3).
- Large results: `Execute` with a row limit on a named portal, fetched in pages, so a stream never
  holds the whole result. This is stage W-B.

## 5. Pipelining

Three shapes, all measured or checked in the spike:

1. A prefix rides with the first statement (`BEGIN`, context), and a suffix with the last (`COMMIT`).
2. N `Bind`/`Execute` then one `Sync`: one implicit transaction, all or nothing.
3. N × (`Bind`/`Execute`/`Sync`): each request fails alone. Used by the queue and live views later.

**The deadlock.** The spike wrote a whole pipeline before reading. With 400,000 statements the server
blocked writing results while the client blocked writing requests, for ever. The spike's guard (a
10,000 statement cap) is not a fix, because wide rows hit it sooner.

Fix: the calling thread always reads. When the encoded request is larger than a threshold (64 KiB,
below a default socket buffer), a second virtual thread writes while the caller reads; a socket
channel allows one reader and one writer at once. Small requests, which are nearly all requests,
stay on one thread with no hand-off. The acceptance test is the spike's own: 400,000 pipelined
statements with wide rows complete.

A permanent reader thread per connection with shared, multiplexed connections was considered and
left out: it puts a hand-off on every request, breaks the zero-copy row, and cannot carry
transactions. Revisit only if connection count becomes the limit.

## 6. Deadlines, cancellation, liveness

No blocking call is unbounded (Req 7, D15).

- **Statement deadline.** The server enforces it: `statement_timeout` is set transaction-locally in
  the piggybacked prefix. The client is the backstop: one watchdog (a timer wheel on a single
  virtual thread, no thread per connection) sends `CancelRequest` on a second connection at the
  deadline and closes the channel after a short grace. Closing unblocks the reader.
- **Connect, TLS handshake and authentication** share one connect deadline under the same watchdog.
- **Interrupt.** Interrupting a virtual thread blocked on a channel closes the channel; that is how
  NIO works. So an interrupt means: best-effort `CancelRequest`, connection discarded, result
  `Cancelled`, interrupt flag preserved.
- **Liveness.** `SO_KEEPALIVE` with short idle and interval values through the JDK's extended socket
  options, `idle_in_transaction_session_timeout` as a start-up parameter, and a zero-wait read on any
  connection idle for more than a second before it is leased, which sees a `FATAL` or end of stream
  without a round trip. The mechanism for the zero-wait read on a virtual thread is to be measured
  in W3; the fallback is an idle-age limit with a one-statement ping.
- **A failure before any request byte is written** is retried once on a fresh connection, invisibly.
  A failure after that is never retried by the wire client.

## 7. Types

Stage W-A: bool, int2, int4, int8, float4, float8, numeric, text and varchar, bytea, uuid, date,
time, timestamp, timestamptz, jsonb, enums, and one-dimensional arrays of each with NULL elements.

- Every decoder checks the column OID and the value length, and array decoders check the element
  OID and dimension count. Two or more dimensions is a typed failure naming the column (D21).
- Exact arithmetic everywhere (`Math.multiplyExact`, range checks). `infinity` dates and timestamps,
  and numeric `NaN` and `Infinity`, are represented or refused explicitly, per type (D22).
- `LocalDateTime` binds only to `timestamp`; `Instant` and `OffsetDateTime` only to `timestamptz`.
- `numeric` encoding refuses a scale or exponent beyond PostgreSQL's limits before allocating.
- Enum and other non-built-in OIDs are resolved by name once per connection.

Row decoding keeps the spike's design: one direct read buffer per connection, a flyweight row valid
only inside the mapper call, no per-row allocation by the client. Buffers start at 16 KiB, grow only
as bytes arrive, are capped (64 MiB per message by default, configurable), and shrink back when a
lease ends.

## 8. Other connection kinds

- **Listener** (stage W-B): a dedicated connection that delivers `NOTIFY` payloads; channel names
  are validated identifiers.
- **COPY in and out** (stage W-B): for bulk load and export.
- **Replication** (stage W-C, with live views): a separate class, because the walsender accepts only
  simple-query commands. It exposes fixed command builders with validated identifiers and no
  free-form text, and runs on the `stream` role's credentials, which the query pool never sees
  (Req 26).

Multi-host connection strings and client-side failover are out. A managed PostgreSQL exposes one
endpoint; after a failover the pool reconnects, resolving DNS again on every connect.

## 9. How it is proven

The review's finding was that 0.2.0's tests ran lines without checking guarantees. Each gate below
is part of the definition of done, and none of the classes here are excluded from coverage.

| Gate | What it shows |
|---|---|
| Server as oracle | For every type: bytes produced by the client are accepted by the server and read back equal; bytes from the server's `*_send` decode equal. Property-based, including boundary and special values. No encode-then-decode-with-the-same-class tests. |
| Differential | The same values through pgjdbc (test scope only) give the same results. |
| Fault proxy | An in-test TCP proxy cuts, stalls and truncates the stream at every message boundary and at random byte offsets, in both directions. After every fault: a `Result`, no hang, no exception, and the next lease returns the right rows for the right caller. |
| Fuzzing | Jazzer (test scope) against the message reader, row binding, error parsing, the authentication state machine and SCRAM parsing, with a scripted hostile server. Corpus kept in the repository. |
| Mutation testing | PIT on the protocol, codec and cache packages; a surviving mutant is a missing test. |
| Schema change | `ALTER TABLE` and `DEALLOCATE ALL` between calls; statements recover without a restart. |
| Session matrix | The D19 list (role, settings, `search_path`, timeouts, temp tables, advisory locks, `LISTEN`, pending notifications, hand-prepared statements) across two leases of one physical connection. |
| Native image | The whole suite also runs as a GraalVM native image, locally and before each release. |
| Benchmark | The spike's four workloads, three interleaved rounds. Floors: point select at or above pgjdbc; 20-query pipeline at least nine times pgjdbc; no workload more than 5% below the spike arm with TLS off. TLS-on numbers published beside them. |

CI credits are short, so fuzzing, mutation testing, the native-image run and the benchmark run
locally and at release, not on every push.

## 10. Stages and work breakdown (each row becomes one spec)

**W-A, needed by the core API**

| # | Spec | Depends on |
|---|---|---|
| W1 | Message framing, buffers, the single exchange loop, start-up, error and notice parsing | none |
| W2 | Extended protocol, statement cache with eviction and invalidation, shape reconciliation | W1 |
| W3 | Deadlines, watchdog, cancel, interrupt, keepalive, idle check | W1 |
| W4 | TLS (both negotiation forms) and SCRAM with channel binding and SASLprep | W1 |
| W5 | Scalar codecs with the server-oracle suite | W2 |
| W6 | Array, numeric, jsonb and enum codecs | W5 |
| W7 | Pipelining shapes and the concurrent writer | W2 |
| W8 | Fault proxy suite, fuzz harness, mutation gate, benchmark harness ported from the spike | W2 to W7 |

**W-B:** portals and streaming; COPY; listener. **W-C:** replication connection.

W1 and the core's A1 and A2 have no dependencies and can start together.

## 11. Exit criteria for W-A

1. Every gate in section 9 passes, with the benchmark floors met on the spike machine.
2. `runtime.md` D3, D6, D7, D8, D13, D14, D15, D21, D22, D23, D24 each have a test that fails when
   the guard is removed.
3. Zero dependencies outside the JDK in main scope; the native image builds with no reflection
   configuration.
4. Under 10,000 virtual threads on a pool of 16, the starvation probe's worst start delay stays
   under 10 ms and no pinned-thread event comes from socket I/O.

## 12. Decisions for Uday

1. **`SSLSocket` first, `SSLEngine` only if measured overhead demands it.** Recommended.
2. **No shared, multiplexed connections in 1.0.** Recommended.
3. **Authentication is SCRAM only**, with the Cloud SQL IAM question in section 3 open until the
   cloud is chosen.
4. **Jazzer, PIT and pgjdbc as test-scope dependencies.** They never reach the published artifact.
   Recommended.
5. **TLS 1.3 minimum, with no TLS 1.2 option.** Recommended unless a client's private cloud cannot
   offer it.
