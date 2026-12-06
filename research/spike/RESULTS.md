# Spike results

2026-11-22. Specification: `SPIKE.md`. Raw data: `final-results.jsonl` (102 runs). Driver:
`final-bench.py`. Each arm's own account is in its `NOTES.md`.

## Conditions

- One machine: 4 cores, 14 GB. PostgreSQL 18.7 in a rootless podman container on the same machine,
  reached through podman's port forwarder. Trust authentication, no TLS.
- Pool of 16 connections. 5 s warm-up, 20 s measured, three rounds, variants interleaved within each
  round. Figures are the median of three; the spread was under 10% everywhere.
- The database and the port forwarder share the 4 cores with the client, so the database is the
  bottleneck. Throughput gaps between clients are therefore smaller here than they would be against
  a separate database host; client CPU seconds show the client's own cost.
- No run had an error, and every arm's correctness check passed after each regulated run.
- Round trips per regulated write: 5 in the libpq, pure-Java and Rust arms, 6 with pgjdbc.
- The pgjdbc baseline uses HikariCP, whose pool is not first-come-first-served. Its low median and
  very high 99th percentile at high concurrency come from that queueing policy, not the driver.

## Requests per second (median of three)

| Workload @ tasks | pgjdbc | libpq FFM | pure Java | pure Java native | libpq native | Rust |
|---|---|---|---|---|---|---|
| point @16 | 46,356 | 46,763 | 48,289 | | | 51,142 |
| point @64 | 41,756 | 44,996 | 45,678 | 42,325 | 12,487 | 51,193 |
| point @256 | 42,657 | 44,352 | 44,559 | | | 50,573 |
| 20 queries @16 | 2,413 | 22,512 | 23,264 | | | 10,303 |
| 20 queries @64 | 2,322 | 21,111 | 23,095 | 22,384 | 1,606 | 10,246 |
| update @64 | 9,620 | 10,549 | 10,456 | | | 11,739 |
| regulated write @64 | 5,175 | 6,257 | 6,197 | 5,929 | 2,355 | 6,871 |

## 99th-percentile latency, milliseconds

| Workload @ tasks | pgjdbc | libpq FFM | pure Java | pure Java native | libpq native | Rust |
|---|---|---|---|---|---|---|
| point @64 | 40.6 | 4.6 | 4.6 | 4.8 | 8.7 | 3.5 |
| point @256 | 168.8 | 12.1 | 12.1 | | | 10.2 |
| 20 queries @64 | 738.2 | 6.5 | 6.2 | 6.3 | 55.3 | 9.9 |
| regulated write @64 | 133.2 | 17.2 | 16.9 | 18.0 | 36.6 | 14.8 |

## Client cost at point @64

| | pgjdbc | libpq FFM | pure Java | pure Java native | libpq native | Rust |
|---|---|---|---|---|---|---|
| Peak memory, MB | 243 | 246 | 226 | 62 | 82 | 11 |
| CPU seconds in 20 s | 29.8 | 25.4 | 25.9 | 26.1 | 54.1 | 16.8 |

## Build facts

| | libpq FFM | pure Java | Rust |
|---|---|---|---|
| Main lines of code | 1,953 | 1,162 (wire client) | 725 |
| Runtime dependencies | system libpq | none | 10 direct, 124 packages |
| Native binary | 27 MB | 17 MB, mostly static | 1.2 MB |
| Start to first query | 10–15 ms native, ~430 ms JVM | 7–9 ms native, 72–97 ms JVM | 3–9 ms |
| Agent time to finish | 22 min | 24 min (includes the pgjdbc baseline) | 12 min |
| Pinned virtual threads under load | 0 | 0 from socket I/O | n/a |

## Findings

1. **libpq through FFM is out.** On the JVM it equals the pure-Java client. As a native image it is
   3.6 to 14 times slower with twice the CPU, because a native call costs microseconds there. It was
   also the largest and hardest arm, and its own author advised against it.
2. **Pure Java matches or beats libpq on every workload**, with no dependencies, no native code and
   a working native image within 3–7% of the JVM at a quarter of the memory.
3. **Pipelining is the big lever.** Twenty queries in one round trip gave ten times pgjdbc's
   throughput.
4. **Rust is about 10% faster on single-statement work**, with a third less client CPU and
   one-twentieth of the memory. On the 20-query workload it was 2.2 times slower than pure Java,
   because `tokio-postgres` sends each query as its own unit where the Java client sends one batch.
   A hand-written Rust batch would likely close that gap; the spike did not test it.
5. **Rust was the cheapest arm to build**, but it used two mature libraries, while the Java arm
   wrote the protocol itself.

## Limits of this spike

- One small machine with the database on it; no TLS; trust authentication only in the measured runs.
- Twenty-second runs. No long soak, no failure injection during measurement.
- The native images were built with GraalVM Community, compatibility CPU target, no profile-guided
  optimisation.
- The slice is the easy part of a client. TLS, timeouts, cancellation, failover and most data types
  are not built in any arm.
