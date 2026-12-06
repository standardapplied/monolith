# Arm A `ffm-async` — notes

2026-11-22. libpq 16.15 (host `libpq.so.5`) through the Java 25 FFM API, non-blocking only, against
PostgreSQL 18.7.

## What was built

- `Libpq` — 23 downcall handles. Pointers are passed as `long`; connection and result handles are raw
  addresses. Pure accessors (`PQgetvalue`, `PQgetlength`, `PQgetisnull`, `PQntuples`, `PQnfields`,
  `PQresultStatus`) use `Linker.Option.critical(false)`.
- `Poller` — one platform thread per poller (default 1, `--pollers N`) blocked in `epoll_wait` through
  FFM. A virtual thread that must wait arms its socket with `EPOLL_CTL_MOD` + `EPOLLONESHOT` (a short
  system call) and parks; the poller stores the readiness bits and unparks it.
- `Conn` — every connection is put in non-blocking mode and in **pipeline mode for its whole life**.
  There is one code path, `run(Query...)`: send `Parse` (first use only, with parameter type OIDs) and
  `Bind/Execute` for every query, one `Sync`, flush, then read the results in order. A single query is
  a pipeline of one.
- `Pool` — fair semaphore plus a LIFO deque. Broken connections are closed and replaced on one
  platform thread (`pg-connect`), which is also the only thread that calls the blocking
  `PQconnectdb` and `PQfinish`. `Conn.open`/`close` throw if called on a virtual thread.
- `Tx` — transaction scope. `BEGIN` and `SELECT set_config('app.tenant', $1, true)` are not sent on
  their own: they travel in the same pipeline as the first statement. A statement error is remembered,
  so a body that ignores an `Err` and returns `Ok` still gets `Err` and a `ROLLBACK`, never a silent
  `COMMIT` that the server turned into a rollback.
- `Result` (sealed `Ok`/`Err`), `Param` (sealed, each carries its OID), `Statement` (SQL, OIDs and the
  C strings allocated once), `Query` (statement + params + mapper + result slot), `Rows` (view of a
  `PGresult`, valid only inside the mapper).
- `Crypto`, `Workloads`, `Check`, `Bench`, `Probe` — the slice, the checks and the runner.

### Round trips per request

| Workload | Round trips | What travels together |
|---|---|---|
| point | 1 | query + Sync |
| multi20 | 1 | 20 queries + Sync |
| update | 3 | `BEGIN`+select / update / `COMMIT` |
| regulated (default) | 3 | `BEGIN`+set tenant+insert patient+lock head / insert ledger+update head / `COMMIT` |
| regulated `--sequential-tx` | 5 | `BEGIN`+set tenant+insert patient / lock head / insert ledger / update head / `COMMIT` |

**Comparability warning.** The default `regulated` pipelines statements that do not depend on each
other. If the other arms send one statement per round trip, compare against `--sequential-tx`.
`COMMIT` could also be folded into the last pipeline (2 round trips); not done, because it needs an
API in which the caller declares the last batch.

The pool is fair (FIFO). An unfair pool gave a much better p50 and a far worse p99 at concurrency 512
(see bugs); check that the other arms' pools are also fair before comparing percentiles.

## No blocking in native code on virtual threads

Calls made on virtual threads: `PQsendPrepare`, `PQsendQueryPrepared`, `PQpipelineSync`, `PQflush`,
`PQconsumeInput`, `PQisBusy`, `PQgetResult` (only after `PQisBusy` returned 0), `PQclear`, the
accessors, and `epoll_ctl`. With the socket non-blocking none of them waits. Blocking calls
(`PQconnectdb`, `PQfinish`, `epoll_wait`) run only on platform threads.

Probe smoke run (concurrency 512, 5 s, machine at load average 40): `pinned_events` 0 with the JFR
threshold removed, `probe_max_us` 2866. Before classes were warmed on the main thread JFR showed 4–6
events, all "waited for initialization of spike.Workloads" or class loading, none from libpq.

## Copies per value

Parameters (user space, before the kernel copy in `send`):

| Type | Copies | Path |
|---|---|---|
| int4, int8, uuid | 2 | written straight into the connection's native scratch block → libpq output buffer |
| bytea | 2 | `byte[]` → scratch → libpq output buffer |
| text | 3 | `String` → UTF-8 `byte[]` → scratch → libpq output buffer |

Results (user space, after the kernel copy in `recv`):

| Type | Copies | Path |
|---|---|---|
| int4, int8, uuid | 2, both inside libpq | libpq input buffer → `PGresult` → read in place, no allocation |
| bytea | 3 | … → `byte[]` |
| text | 4 | … → `byte[]` → `String` |

The two copies inside libpq cannot be removed through its public API: single-row and chunked modes
still copy each row into a `PGresult`. Each value read costs two critical downcalls (`PQgetlength`,
`PQgetvalue`).

Every `PGresult` is cleared in a `finally` in `Conn.drain`/`drainSync`; results exist only inside
those two methods, so there is no path on which user code holds one.

## Lines of code (`wc -l`, main code only)

| Part | Files | Lines |
|---|---|---|
| Data layer | Libpq 279, Conn 251, Pool 143, Poller 138, Param 98, Rows 78, Tx 65, Query 49, Statement 35, Result 31 | 1167 |
| Slice | Workloads 127, Crypto 90 | 217 |
| Runner and checks | Check 268, Bench 234, Probe 67 | 569 |
| **Total** | 15 files | **1953** |

Plus 19 lines of native-image metadata. No tests besides `--check`.

## Dependencies

- Runtime: the JDK (modules `java.base`, `jdk.jfr` for the probe) and the system **libpq.so.5**
  (16.15 here), found by `dlopen`; override with `-Dspike.libpq=/path`. libpq itself pulls in OpenSSL,
  GSSAPI/Kerberos and LDAP libraries.
- glibc `epoll_create1`, `epoll_ctl`, `epoll_wait`: Linux only.
- Build: Maven with the default compiler plugin. No Maven dependencies at all.

## Smoke runs (NOT the final benchmark)

5 s measured, 2 s warm-up, concurrency 32, pool 16, one poller, JVM. The machine had a load average
near 40 on 4 cores (other arms building), so these prove the runner works and nothing more.

| Workload | rps | p50 µs | p99 µs | errors |
|---|---|---|---|---|
| point | 44,043 | 600 | 2,891 | 0 |
| multi20 | 21,423 | 1,289 | 3,853 | 0 |
| update | 10,343 | 2,749 | 6,491 | 0 |
| regulated | 7,942 | 3,649 | 8,396 | 0 |
| regulated `--sequential-tx` | 6,062 | 4,872 | 10,485 | 0 |
| point, concurrency 512, `--probe` | 43,572 | 11,085 | 18,822 | 0 |

`pg_stat_user_tables.idx_scan` on `world` confirmed that a multi20 request really runs 20 index scans.

## Native image

`native.sh` builds with `ghcr.io/graalvm/native-image-community:25`; the binary runs on the host,
which has libpq5 (the container has none; it is not needed at build time because the library is
opened at run time).

- **It builds and passes `--check`.** 27,069,512 bytes (27.1 MB). Build 42–56 s.
- **Start-up to first successful query: 10–15 ms** (`time target/bench-native --ping`, five runs)
  against 420–445 ms for the JVM.
- **Throughput is far worse than on the JVM**: smoke runs gave point 12,438 rps (JVM 44,043) and
  multi20 1,520 rps (JVM 21,423), with 2–3× the CPU. A micro-measurement shows why: one downcall
  costs about **4 µs** in the image against about 4 ns on HotSpot, and a `MemorySegment` get+set
  about 120 ns against under 1 ns. Downcall handles are created at run time, so the image invokes
  them through its method-handle interpreter instead of compiled code. One attempt to fix it — a
  build-time-initialized class holding an address-less `Linker.downcallHandle(descriptor)` — crashed
  the builder (`VMError: unexpected input could not be handled: linkToNative`). I stopped there. As
  measured, native image + FFM is usable for start-up-sensitive tools, not for a hot data path.
- Two things had to change for the image: 13 downcall signatures listed under `foreign.downcalls`
  (critical and `captureCallState` variants are separate entries), and `Arena.ofShared()` replaced by
  `Arena.ofAuto()` because closing a shared arena throws unless built with `-H:+SharedArenaSupport`.
- JFR is compiled in (`--enable-monitoring=jfr`); the probe ran and reported 0 pinned events.

## Build-and-fix iterations and where the time went

About 20 minutes of agent wall-clock in total; this is not a human estimate.

| # | What | Outcome |
|---|---|---|
| 1 | Wrote all 15 files, compiled | Compiled first time; `--setup`, `--check`, `--ping` passed first run |
| 2 | First smoke runs | Two findings, below: unfair pool, class-init pinning noise. Fixed, re-run clean |
| 3 | Native build 1 | Built first time; every run ended with `Arena.ofShared` unsupported on close |
| 4 | Native build 2 | Works; revealed the 4–13× slowdown |
| 5, 6 | Two micro-measurement builds | Located the 4 µs downcall; the attempted fix crashed the builder |
| 7 | Added the large-pipeline check, removed the micro code, final native build | Clean |

Rough split: design before typing about a third; writing about a third; native image (four of the
seven builds and all of the surprises) about a third. The libpq state machine itself needed no fix,
but that reflects prior knowledge of pipeline-mode rules that are easy to get wrong (below), not that
the approach is easy.

## Bugs and findings

| Finding | How found | Time to find and fix |
|---|---|---|
| Pool was unfair: `LinkedBlockingDeque` let the releasing thread take the connection straight back. Concurrency 512: p50 433 µs but p99 314 ms, max 1.2 s. Replaced by a fair semaphore: p50 11 ms, p99 19–22 ms | first smoke run | ~2 min |
| 4–6 `jdk.VirtualThreadPinned` events from class initialization when 512 threads start at once. One warm-up request on the main thread removed them | printing the JFR events | ~2 min |
| `Arena.ofShared().close()` unsupported in the native image by default | first native run | ~1 min |
| Native-image downcalls ~1000× slower than HotSpot | smoke run, then a micro-measurement | ~5 min to locate; not fixed |
| `ProcessHandle.startInstant()` is too coarse to measure start-up (reported 850 ms for a 14 ms process); removed, use `time` | comparing with `time` | ~1 min |

No correctness bug was found by `--check`. A tamper test (one ledger payload changed with psql) made
`--check` fail as it should. Killing all 16 backends mid-run produced 16 `Err(08006)` and the pool
recovered by itself.

## What was hard

1. **Pipeline-mode result protocol.** Each command yields its result and then a `NULL`; the `Sync`
   yields `PGRES_PIPELINE_SYNC` and no `NULL`; after an error everything up to the `Sync` is
   `PGRES_PIPELINE_ABORTED`; a `Parse` sent in the pipeline has its own result. `PQgetResult` blocks
   internally if called while `PQisBusy` is true, so one misplaced call silently reintroduces
   carrier pinning. Nothing in the type system helps; it is a protocol kept in the programmer's head.
2. **Wake-up without lost or stale events.** Edge-triggered epoll looked cheaper (no `epoll_ctl` per
   wait) but is unsafe because `PQconsumeInput` does not promise to drain the socket. One-shot
   level-triggered registration plus a readiness field that is cleared before arming is correct, at
   the cost of one extra system call per wait. An idle registration with an empty mask would spin on
   `EPOLLHUP`, so idle sockets stay one-shot too.
3. **Prepared-statement bookkeeping inside a pipeline.** The statement is marked prepared when the
   `Parse` is sent and unmarked if its result is an error or aborted, otherwise one failed pipeline
   poisons the connection's cache.
4. **Native image**, as above.

## Production concerns

- **Memory safety.** Handles are raw addresses and values are read through one unbounded segment.
  A use-after-`PQclear`, a wrong length or a wrong struct layout is a JVM crash or silent corruption,
  not an exception. The mapper-scoped `Rows` narrows this, but the guarantee is by convention.
  `epoll_event` layout is hand-coded per architecture (packed on x86-64, not on aarch64; only x86-64
  was run).
- **Deployment.** Needs a system libpq of a known version on every host and in every container,
  Linux only, `--enable-native-access`. libpq's transitive libraries are part of the attack surface.
- **Native image.** Works but slow, see above.
- **Cancellation and timeouts: none.** No statement timeout, no `PQcancel`, no pool acquire timeout:
  if the database is down, callers wait for ever while the connector retries every second. An
  interrupt while waiting marks the connection broken (so it is replaced); that path is untested.
- **Connection dies mid-pipeline.** Every query of that pipeline is reported as one `Err(08006)`;
  the caller cannot tell which statements the server executed. Outside an explicit transaction a
  pipeline is one implicit transaction, so it is all or nothing, but a lost `COMMIT` reply is
  ambiguous, as with any client. The connection is replaced asynchronously.
- **Connecting blocks.** `PQconnectdb` runs on one platform thread, so reconnects are serial and a
  slow DNS or TLS handshake delays every other replacement. `PQconnectStart`/`PQconnectPoll` would
  fix the socket part but not DNS.
- **Auth and TLS** come free from libpq (SCRAM, certificates, GSS) — its real advantage — but only
  trust auth was exercised here. TLS in non-blocking mode adds cases (`PQflush` needing a read) that
  the flush loop is written for but that were not tested.
- **Failover.** libpq's multi-host conninfo and `target_session_attrs` would work unchanged; untested.
- **One poller thread** is a single point of failure: if it dies the process halts (exit 70) rather
  than hang. Its capacity at the final benchmark's rates is unmeasured; `--pollers` exists.
- **Per-wait cost.** Every round trip pays `epoll_ctl` + park + unpark from a foreign thread into the
  virtual-thread scheduler, on top of libpq's own `send`/`recv`. The JDK's own socket poller does the
  same work for a pure-Java client without the extra buffer copies.

## Missing compared with a production client

Statement and acquire timeouts; query cancellation; prepared-statement invalidation after DDL
(`0A000`, `26000`) and cache eviction (the cache is a bit set that only grows); `NULL` parameters;
more types (numeric, timestamps, arrays, json); result streaming for large results (a whole
`PGresult` is materialized); COPY; LISTEN/NOTIFY; notice handling (notices go to stderr); savepoints
and nested-transaction refusal; isolation levels and retry on serialization failure; connection
validation, maximum lifetime and idle eviction; TLS configuration surface; metrics and tracing;
graceful shutdown that waits for borrowed connections; unit tests; aarch64 and macOS; the
test-only default encryption key (`SPIKE_KEY` overrides it) replaced by real key management.
