# Arm C `rust` — notes

2026-11-22. Rust 1.100.0 stable (edition 2024), built in `docker.io/library/rust:1-bookworm`.

## What was built

The full slice from SPIKE.md, all four workloads, `--setup`, `--check`, and the bench runner.

| File | Lines (`wc -l`) | Content |
|---|---|---|
| `src/db.rs` | 219 | Data layer: pool, `DbError`/`DbResult`, typed statements, transaction scope with tenant, AES-256-GCM field cipher, ledger append |
| `src/slice.rs` | 260 | Schema, the four workloads, correctness checks |
| `src/main.rs` | 246 | Flags, closed-loop runner, histogram, JSON line |
| **Total main code** | **725** | plus `run.sh` 28, `Cargo.toml` 23 |

There are no tests besides `--check`; it is the test.

How each slice item is met:

1. Pool: `deadpool-postgres`, `max_size = --pool`, `RecyclingMethod::Fast` (no query on checkout).
2. Errors: every API returns `Result<T, DbError>`. No `unwrap` on a database path; `Row::try_get`
   everywhere. Four `expect` calls remain, all on in-process invariants (histogram bounds, mutex).
3. Typed parameters: each statement is a `static Sql { text, types: &[Type::INT4, ...] }`, prepared
   with `prepare_typed`, so every parameter's OID goes in the Parse message. `tokio-postgres` then
   checks each Rust value against the declared type at bind time. A mismatch is a runtime `Err`,
   not a compile error.
4. Statement cache: `prepare_typed_cached`, deadpool's per-connection cache keyed by SQL and types.
5. Transaction scope: `db.transaction(Some(tenant), async |tx| { ... })`. Sets
   `set_config('app.tenant', $1, true)`, commits on `Ok`, rolls back when the body returns `Err`
   or the future is dropped.
6. Field encryption: `aes-gcm`, 12 random bytes from `rand::rng()` (ChaCha, OS-seeded) per value,
   stored as `nonce || ciphertext || tag`. Associated data = tenant, `patient`, `ssn`, and the 16 raw
   UUID bytes, concatenated.
7. Ledger: `SELECT ... FOR UPDATE` on `ledger_head`, `SHA-256(prev || tenant || payload)`, insert,
   update head, in the same transaction.

### Things the person running the final benchmark must know

- **`--tx-pipeline` (off by default).** By default the statements inside a transaction are awaited
  one after another, the literal reading of W3/W4: `update` is 4 round trips, `regulated` is 7.
  With `--tx-pipeline`, statements that do not depend on each other are issued together
  (`update`: 3 round trips; `regulated`: 5). Choose the mode that matches what the Java arms do.
  The JSON line carries one extra field, `"tx_pipeline"`, to record it. `multi20` always pipelines.
- `BEGIN` and `COMMIT` are each their own round trip (`tokio-postgres` sends them as simple
  queries). Pipelining `BEGIN` with the first statement would need to bypass its `Transaction` type.
- The field key is `SHA-256(SPIKE_FIELD_KEY)`, with a fixed spike-only default. `--check` must run
  with the same key as the run that wrote the rows.
- `--check` writes: it runs 640 regulated appends and 320 updates before verifying.
- Latencies go into an HDR histogram with 3 significant digits, so percentiles and `max_us` are
  within 0.1 % of exact. This keeps `rss_mb` honest (no multi-million-entry latency vector).
- `errors` counts failed requests in warm-up too; failed requests are not in the percentiles.
- `rss_mb` and `cpu_seconds` come from one `getrusage(RUSAGE_SELF)` call (`ru_maxrss` is the same
  kernel peak-RSS counter as `VmHWM`). That call is the only `unsafe` block.
- Tokio uses its default of one worker thread per core (4).

## How the binary runs

**Natively on the host, no container.** `run.sh` builds in the container for target
`x86_64-unknown-linux-gnu` and then executes `target/x86_64-unknown-linux-gnu/release/bench`
directly on the host. The binary links only `libc`, `libm` and `libgcc_s`, which the host has, and
bookworm's glibc is older than the host's. If the binary cannot start, `run.sh` falls back to
running it in the container and says so on stderr. It rebuilds only when `src/` or `Cargo.toml` is
newer than the binary.

The static musl binary also builds and runs on the host (`SPIKE_TARGET=x86_64-unknown-linux-musl
./run.sh ...`), with no C toolchain needed. It is **not** the default because musl's allocator is
slow under threads: in a smoke comparison `multi20` did about 6,600 requests/s against 10,000 for
the glibc build, with twice the CPU. `point` was about 6 % slower. The standard fix is `mimalloc`
or `jemalloc`, which needs a C compiler for the musl target (`musl-tools`); not done.

| | glibc (default) | musl static |
|---|---|---|
| Release binary size (stripped, fat LTO, `panic=abort`) | 1,278,792 bytes (1.2 MB) | 1,413,992 bytes (1.3 MB) |
| Start to first successful query, process exit included (`time bench --ping`, 10 runs) | 5–9 ms under load, 3–6 ms earlier | 4–6 ms |

`--ping` connects, prepares and runs one point select.

## Smoke runs (NOT benchmark results)

5 seconds, concurrency 16, pool 16, 2 seconds warm-up, while the other two arms were building and
running: the load average was 36 to 40 on 4 cores. The same command varied by 20 to 45 % between
runs. These prove the runner works and nothing else.

| Workload | requests/s | p50 µs | p99 µs | rss MB | Note |
|---|---|---|---|---|---|
| point | 38,400 – 49,400 | 239 – 286 | 2,230 – 2,590 | 8.4 | |
| multi20 | 5,400 – 9,900 | 1,430 – 2,660 | 4,400 – 9,100 | 10.9 | 20 selects pipelined |
| update | 9,800 – 10,300 | 1,410 | 3,800 – 4,150 | 8.2 | sequential |
| regulated | 5,750 – 5,840 | 2,450 – 2,490 | 6,400 – 6,660 | 8.8 | sequential |
| update `--tx-pipeline` | 7,200 – 11,500 | 1,200 – 1,760 | 3,800 – 7,350 | 8.8 | |
| regulated `--tx-pipeline` | 3,100 – 6,500 | 2,130 – 4,480 | 6,130 – 14,300 | 8.8 | |

Zero errors in every run. `--check` passed after every run.

## Correctness checks (`--check`)

- Reads: the whole `world` table is read through the simple-query text protocol, then 200 `point`
  and 20 `multi20` results are compared with it. `point` and `multi20` bench runs do this first too.
- Tenant scope: `current_setting('app.tenant')` is the tenant inside the transaction and empty on
  32 later checkouts.
- Ledger: all 64 tenants, gapless from 1, `prev_hash` chained, `entry_hash` recomputed, head equal
  to the last entry.
- Encryption: up to 500 `ssn` values decrypt with the right associated data and fail with another
  row id.
- Cancellation: 320 of the 640 appends run under a random 0–3 ms timeout, so 120 to 260 are dropped
  mid-transaction per run; the ledger must still verify and no tenant setting may leak.

I confirmed the checks fail when they should: a changed ledger payload, a deleted ledger row, a
changed patient tenant and a wrong key each made `--check` exit 1 with the right message.

## Dependencies

Direct (10): `tokio` 1.54.1, `tokio-postgres` 0.7.18 (feature `with-uuid-1`), `deadpool-postgres`
0.14.2, `futures-util` 0.3.34, `aes-gcm` 0.10.3, `sha2` 0.10.9, `rand` 0.9.5, `uuid` 1.29.3,
`hdrhistogram` 7.6.0 (no default features), `libc` 0.2.191.

`Cargo.lock` holds 124 packages in total, including ones for other platforms that are never
compiled. That transitive count is the real supply-chain cost next to Arm B's zero. `aes-gcm`,
`sha2` and `rand` were deliberately held one minor version back (0.10/0.10/0.9; 0.11/0.11/0.10
exist) because those are the versions whose APIs I know; the RustCrypto and `rand` crates change
their APIs between minor versions often.

## Effort, honestly

Wall time from reading the spec to the last smoke run: about 10 minutes of tool time, then this
file.

| | |
|---|---|
| Compile attempts before the first green build | 2 |
| Compiler errors in the failed attempt | 2 distinct causes (9 error messages) |
| Runtime bugs after it compiled | 0 — `--setup`, `--check` and all four workloads worked on the first run |
| Later edits (error cause text, `--version`, cancellation check, a lint fix) | 4, each compiled first time |
| Total compiler invocations | 2 `check`, 6 release builds, 1 `clippy` |

The two compiler errors:

1. `futures_util::try_join!` does not exist without the `async-await-macro` feature. Replaced by
   the function `futures_util::future::try_join`. Seconds to fix.
2. deadpool's `GenericClient` is implemented for the pooled `Object`, not for the `ClientWrapper`
   it derefs to, so `&*client` was wrong and `&client` right. The compiler's message named the
   types that do implement the trait. Seconds to fix.

Both were wrong guesses about crate APIs, not ownership or lifetime problems. The parts I expected
to fight did not fight: an async closure borrowing locals (`async |tx| { ... }`, stable since
1.85) passed through a generic function into `tokio::spawn` compiled with no `Send` or lifetime
error, and so did 20 futures borrowing one client.

Build times, with `-j 2`, on a machine at load average 36 to 40:

| | |
|---|---|
| Image pull | 13 s |
| First `cargo check` with crate download | 10 s |
| Clean release build, fat LTO, one codegen unit | 17 – 22 s |
| Release rebuild after a source edit | 7 s |
| `cargo check` after a source edit | under 1 s |
| `target/` on disk | 351 MB for two targets; cargo cache 77 MB |

Where the time went: almost all of it into designing the three files before the first compile.
Build waiting was about 2 minutes in total. Nothing was spent debugging.

Caveat on the hypothesis: this slice sits exactly on the well-trodden path of `tokio-postgres`
and deadpool. It says little about effort where no crate exists (see the replication consumer
below).

## Bugs hit

None at run time. One behaviour worth recording, found by the cancellation check and not a bug:
some appends that timed out on the client were committed anyway (in one run 192 timed out but only
154 were missing from the ledger). The timeout fired after `COMMIT` was sent and before its reply
arrived. This is the in-doubt commit every client has; a production layer must surface it as
"outcome unknown", not as "failed".

## What matters at production scale

Verified here:

- **Connection death mid-pipeline.** I terminated all 16 backends during a `multi20` run and
  during a pipelined `regulated` run. Every in-flight request got
  `Err(57P01 terminating connection due to administrator command)`; 29 and 22 requests failed;
  no panic and no hang; the pool replaced the connections and the run carried on; `--check`
  passed afterwards.
- **Cancellation.** Dropping a future mid-transaction rolls the transaction back and returns a
  usable connection (the cancellation check above). `tokio-postgres` queues the `ROLLBACK` when
  the `Transaction` is dropped, so the next user of the connection is ordered after it.
- **Memory.** 8 to 11 MB peak RSS in every smoke run.

Not done or not verified:

- Auth: only `trust` was exercised. `tokio-postgres` implements SCRAM-SHA-256 (with channel
  binding under TLS), MD5 and cleartext; none was tested here. No GSS/SSPI support exists.
- TLS: `NoTls`. It needs `tokio-postgres-rustls` or `postgres-native-tls`; not tested.
- Query cancellation on the server (`CancelRequest`): supported by `cancel_token()`; not used.
  Dropping a future stops waiting but the server keeps running the statement.
- Timeouts: none. Pool checkout waits for ever; no statement, connect or idle timeout is set.
- Failover: `tokio-postgres` accepts several hosts and `target_session_attrs`; not tested. The
  pool has no health check beyond "is the socket closed" at checkout (`RecyclingMethod::Fast`).
- The statement cache is unbounded and is not invalidated on schema change (cached plan errors
  would reach the caller).
- Associated data is a plain concatenation, as the spec says. `("ab","c")` and `("a","bc")`
  collide; production needs length prefixes.
- One key, no key id in the stored value, so no rotation.
- No retry on serialization failure or deadlock, no savepoints, no `COPY`, no `LISTEN/NOTIFY`
  handling, no row streaming (`query` collects into a `Vec`; `query_raw` exists), no metrics or
  tracing.
- Memory safety: one `unsafe` block of ours (`getrusage`). The dependencies contain `unsafe`
  (tokio, `bytes`, the AES-NI and SHA-NI intrinsics) that we do not audit.
- Throughput ceiling: `tokio-postgres` runs each connection as its own task and passes every
  request and response through a channel. That is what makes implicit pipelining and safe
  cancellation work, and it costs a task wake-up per round trip. deadpool's statement cache takes
  a mutex and hashes the SQL text on every call.

## Rust against Java for the rest of the system

"Verified" means I saw it in this spike. Everything else is general knowledge and should be
treated as such.

**Annotation-driven code generator (proc macros against annotation processors).** General
knowledge; no proc macro was written here. A derive macro sees only the tokens of the item it is
attached to: no type resolution, no view of other types, no knowledge of whether a field's type
implements a trait. A Java annotation processor gets the full type model
(`javax.lang.model`), can look across the compilation unit and can write resource files. So
cross-entity generation (relations, a whole-schema migration, a registry of all entities) is
natural in Java and awkward in Rust, where it is done with trait tricks, `inventory`-style
link-time registries or a `build.rs` step. Proc macros must also live in their own crate, slow the
build, and produce errors that point at the macro call unless spans are handled with care. In
Rust's favour: the generated code is ordinary monomorphised code with no reflection, and
`cargo expand` shows it. Verdict: harder in Rust, most of all for anything that needs a
whole-model view.

**Compile-time-checked SQL.** General knowledge; `sqlx` was not used here. `sqlx::query!` gives
real checking of SQL text, parameter types and result columns, and Java has nothing equal without
a generator such as jOOQ. The price: the compiler needs a live database with the current schema
at build time, or a checked-in `.sqlx` offline cache that `cargo sqlx prepare` must regenerate on
every query change and that CI must verify. Nullability inference is imperfect and needs
overrides; dynamic SQL is not covered. And `sqlx` is its own driver: it does not pipeline the way
`tokio-postgres` does, so choosing it gives up what made `multi20` simple here. Verified in this
spike: with `tokio-postgres` alone, a wrong parameter type is a runtime error. A Monolith-owned
generator could do the same job in either language; in Java it would be an annotation processor
that talks to a database, which is equally possible.

**Logical-replication (pgoutput) consumer.** General knowledge, and the weakest point for Rust.
Released `tokio-postgres` has no replication-protocol support; it has sat in an unmerged pull
request for years. The choices are a fork, a small third-party crate, or writing
the START_REPLICATION / CopyBoth handling and the pgoutput decoder by hand. Java has pgjdbc's
replication API, in production under Debezium for years. If Arm B's hand-written wire client is
the direction, Java would write this by hand too, and then the two are closer: pgoutput decoding
is a few hundred lines in either. Rust's enums and exhaustive `match` suit the message decoding
well. I would expect this component to cost an agent far more iterations than this slice did,
because there is no well-trodden crate to lean on.

**Job queue with cancellation and graceful shutdown.** Part verified. Verified: dropping a future
is cancellation, it works at every `.await`, and the driver stayed consistent under it (rollback
on drop, pool intact, ledger intact). Also verified: the hazard that comes with it, a commit whose
outcome the caller never learns. General knowledge: every `.await` is a point where the code may
simply stop, so any invariant held across an `.await` needs a drop guard; there is no async
`Drop`, so clean-up that must itself await (release a job lease, send a final heartbeat) has to
be spawned or routed through a supervisor; `select!` over futures that are not cancel-safe loses
data silently, and the compiler does not check this. The usual tools (`CancellationToken`,
`JoinSet`, `TaskTracker`) are good. Java 25 has the mirror-image trade: cancellation is
co-operative interruption, which a job can ignore but which never tears code at an arbitrary
point, and `try/finally` clean-up may block. For regulated work, where "a job stopped half-way"
must be impossible to miss, I rate Java's model as easier to get right and Rust's as easier to
make prompt.

**AI agent harness with streaming HTTP.** General knowledge. `reqwest` on `hyper` with an SSE
crate is mature, and `serde` makes provider payloads pleasant: tagged enums map directly onto
content-block unions, and an unknown variant is a decode error or an explicit catch-all, by
choice. Back-pressure and cancelling a stream by dropping it come for free. Harder than Java:
tool registries want trait objects with async methods (`dyn` async traits still need boxing or a
helper crate), recursive async needs boxing, and a plug-in style harness pushes towards
`Arc<dyn Trait + Send + Sync>` everywhere, where Rust's advantages thin out. Provider SDKs are
first-party for Java and mostly community for Rust. Helios already exists in Java; that is a
larger fact than any language property.

### Overall view

For the data layer itself Rust was easy, small and cheap to run: 725 lines, a 1.2 MB binary,
5 ms to first query, 8 to 11 MB of memory, two trivial compile errors and no run-time bug. On
this evidence the hypothesis holds for this slice: unfamiliarity cost nothing, and the compiler's
strictness worked for the agent, not against it (the code was right once it compiled).

What the slice does not show: Rust got here on two mature crates. The parts of Monolith with no
such crate (the replication consumer), or with a model that fits Rust badly (a whole-schema
annotation processor), are where its cost would appear, and the dependency count (124 locked
packages against zero) is a real audit burden for a regulated product. Whether Rust is faster
than the Java arms is for the final benchmark; these smoke numbers cannot say.
