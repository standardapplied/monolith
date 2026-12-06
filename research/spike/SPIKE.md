# Transport and language spike

2026-11-22. Purpose: decide, with measurements, (1) how Monolith talks to PostgreSQL and (2) whether
Java or Rust is the better language for it. Three arms build the same thin slice and run the same
workloads. This is throwaway code: clarity and correctness over polish, no production hardening.

## Arms

| Arm | Directory | What it is |
|---|---|---|
| A `ffm-async` | `~/workspace/monolith-spike/ffm-async` | Java 25. libpq through the FFM API, **non-blocking only**: `PQsetnonblocking`, `PQsendQueryPrepared`/`PQsendQueryParams`, `PQflush`, `PQconsumeInput`, `PQisBusy`, `PQgetResult`, optionally libpq pipeline mode. Waiting for the socket must not happen inside a native call on a virtual thread: use a small number of platform poller threads that park and unpark virtual threads. |
| B `java-wire` | `~/workspace/monolith-spike/java-wire` | Java 25, zero dependencies. The PostgreSQL wire protocol v3 written directly on `java.net`/`java.nio` sockets, blocking I/O on virtual threads. Startup, trust and SCRAM-SHA-256 auth, extended query protocol (Parse/Bind/Describe/Execute/Sync), binary parameters and results, a per-connection prepared-statement cache, and pipelining (several Bind/Execute before one Sync, and several queued requests before reading responses). TLS is out of scope for the spike. Arm B also contains the **baseline**: pgjdbc + HikariCP on virtual threads, behind the same interface. |
| C `rust` | `~/workspace/monolith-spike/rust` | Rust stable, tokio. `tokio-postgres` (with pipelining) and a pool (`deadpool-postgres` or equivalent). Use ecosystem crates freely for crypto and hashing. |

## The slice (same in every arm)

A minimal data layer with:

1. A pool of at most `POOL` connections (default 16).
2. `Result`-style errors (Java: a sealed `Result<T>` with `Ok`/`Err`; Rust: `Result`). No exceptions
   or panics across the API for database errors.
3. Typed parameters: every bound parameter carries its PostgreSQL type OID.
4. Prepared statements cached per connection.
5. A transaction scope that sets a transaction-local tenant: `SELECT set_config('app.tenant', $1, true)`.
6. Field encryption: AES-256-GCM, a fresh 12-byte random nonce per value, one in-process 32-byte key,
   associated data = `tenant || table || column || row id`.
7. A ledger append: `entry_hash = SHA-256(prev_hash || tenant || payload)`, where `prev_hash` is the
   latest entry of that tenant, read `FOR UPDATE` in the same transaction from a per-tenant head row.

## Schema (created by each arm's setup step; database `spike`)

```sql
CREATE TABLE world (id int PRIMARY KEY, randomnumber int NOT NULL);          -- 10,000 rows, ids 1..10000
CREATE TABLE patient (id uuid PRIMARY KEY, tenant text NOT NULL, name text NOT NULL, ssn bytea NOT NULL);
CREATE TABLE ledger_head (tenant text PRIMARY KEY, seq bigint NOT NULL, hash bytea NOT NULL);
CREATE TABLE ledger (tenant text NOT NULL, seq bigint NOT NULL, prev_hash bytea NOT NULL,
                     entry_hash bytea NOT NULL, payload bytea NOT NULL, PRIMARY KEY (tenant, seq));
```

64 tenants, `t00`..`t63`, each with a `ledger_head` row (seq 0, 32 zero bytes).

## Workloads

Each operation is one "request" issued by one concurrent task.

| Id | Request |
|---|---|
| W1 `point` | `SELECT id, randomnumber FROM world WHERE id = $1` for one random id. Decode both ints. |
| W2 `multi20` | 20 point selects for 20 random ids. Use pipelining where the arm supports it; the baseline runs them one after another on one connection. Decode all. |
| W3 `update` | In one transaction: point select of a random id, then `UPDATE world SET randomnumber = $1 WHERE id = $2`. |
| W4 `regulated` | In one transaction for a random tenant: set the tenant; insert one `patient` with an encrypted `ssn`; lock and read that tenant's `ledger_head`; insert the next `ledger` entry; update the head. Commit. |

Correctness checks each arm must pass before any number counts:
- W1/W2 return the stored values (verify against a direct query at start).
- After a W4 run, every tenant's ledger verifies: seq is gapless from 1 and every `entry_hash`
  recomputes; and decrypting a sample of `ssn` values with the right associated data succeeds while
  a swapped row id fails.

## Benchmark runner (in-process, same rules everywhere)

A command-line program `bench` with flags:
`--workload point|multi20|update|regulated --concurrency N --pool P --warmup-seconds 10 --seconds 30 --conninfo ...`

- `N` concurrent tasks (Java: virtual threads; Rust: tokio tasks), each looping requests, closed loop.
- Record each request's latency in nanoseconds; drop the warm-up; at the end print exactly one JSON
  line to stdout:
  `{"arm":"...","workload":"...","concurrency":N,"pool":P,"seconds":30,"requests":R,"errors":E,"rps":X,"p50_us":..,"p90_us":..,"p99_us":..,"p999_us":..,"max_us":..,"rss_mb":..,"cpu_seconds":..}`
  (`rss_mb` = peak resident memory of the process; `cpu_seconds` = user+system CPU of the process).
- Random ids from a fixed seed per task so runs are repeatable.
- Also provide `bench --check` that runs the correctness checks and exits non-zero on failure.

Java arms additionally provide a **starvation probe**: `bench --workload point --concurrency 512
--probe`, which, while the load runs, starts one unrelated virtual thread every 100 ms that only
records how long it took to start running; print `probe_p99_us` and `probe_max_us` in the JSON. Run
the JVM with `-Djdk.tracePinnedThreads=short` is no longer available on JDK 25; use JFR event
`jdk.VirtualThreadPinned` instead and report the count if you can.

## Environment

- Host: 4 cores, 14 GB, Linux x86_64, JDK 25.0.3 at the default `java`, Maven 3.9.14 (`mvn`), podman
  4.9.3, libpq5 installed (`/usr/lib/x86_64-linux-gnu/libpq.so.5`). No Rust, no gcc, no GraalVM on
  the host: use containers (`docker.io/library/rust:1-bookworm`,
  `ghcr.io/graalvm/native-image-community:25`). No gh, jq or unzip. Never use `pkill -f`.
- Each arm develops against **its own** PostgreSQL container on its own port (given in the brief) and
  removes it when done. Image `docker.io/library/postgres:18`, trust auth, database `spike`.
- **Do not run the final benchmark.** While developing, run only short smoke runs (`--seconds 5`,
  low concurrency) to prove the runner works; other arms share these 4 cores. The final runs are done
  afterwards, one arm at a time, on a quiet machine.

## Also required from each arm

- `run.sh`: builds the arm and runs `bench` with the arguments passed to it, so that
  `./run.sh --workload point --concurrency 64 --conninfo "host=localhost port=5432 dbname=spike user=postgres"`
  works from a clean checkout of the directory. `./run.sh --setup --conninfo ...` creates and fills
  the schema; `./run.sh --check --conninfo ...` runs the correctness checks.
- A native binary: Java arms try a GraalVM native image (`native.sh`, built in the container), Rust
  builds `--release`. Report binary size and start-up time to first successful query. If native image
  fails, record exactly why and stop there.
- `NOTES.md`: what was built; lines of code (main code only, counted with `wc -l`); every dependency;
  what was hard; every bug you hit and how long it took to find; anything about the approach that
  would matter at production scale (auth methods not done, TLS, cancellation, failover, memory
  safety, what happens when a connection dies mid-pipeline); and an honest list of what is missing
  compared with a production client.
