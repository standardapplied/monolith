# Landscape study: libpq/FFM vs pure-Java Postgres protocol (2026-11-21)

Two corrections to the brief first: pgjdbc-ng is a JDBC driver, and Go's lib/pq is pure Go rather than a libpq wrapper. Clones are under `/tmp/claude-1000/-home-dev-workspace/4aeae526-3b99-4092-be1e-8a91ce730241/scratchpad/research-transport/`; nothing in them was executed.

## a) Virtual-thread pinning

- **JEP 491** was delivered in JDK 24 and covers `synchronized` only: "virtual threads can acquire, hold, and release monitors, independently of their carriers." https://openjdk.org/jeps/491
- **Native frames in JEP 491**: "if a virtual thread calls native code, either through a native method or the Foreign Function & Memory API, and that native code calls back to Java code that performs a blocking operation or blocks on a monitor, then the virtual thread will be pinned." Its Future Work lists only class loading and class initialisation: "These cases should rarely cause issues but we will revisit them if they prove to be problematic."
- **JEP 444**: "The second limitation is required for proper interaction with native code." https://openjdk.org/jeps/444
- **JDK 25 and JDK 27 docs** carry the same sentence: "A virtual thread is pinned when it runs a native method or a foreign function." https://docs.oracle.com/en/java/javase/27/core/virtual-threads.html (25: same path with `/25/`)
- **Released JDKs**: JDK 26 went GA 2026-03-17 and JDK 27 on 2026-09-15; neither feature list has a Loom pinning JEP. https://openjdk.org/projects/jdk/26/ , https://openjdk.org/projects/jdk/27/
- **JDK 26's only pinning change** is class initialisation: "Virtual Threads Now Unmount from Carrier When Waiting for Another Thread to Execute a Class Initializer." https://www.oracle.com/java/technologies/javase/26-relnote-issues.html (JDK-8369238; https://mail.openjdk.org/pipermail/graal-dev/2025-October/012341.html)
- **Plans to change native-frame pinning**: none found in the JEP index (https://openjdk.org/jeps/0) or the JDK 28 targets (https://openjdk.org/projects/jdk/28/). I did not search the loom-dev archive exhaustively.

A blocking libpq call such as `PQexec` or `PQgetResult` holds its carrier on every released JDK.

## b) GraalVM native image and FFM

Source for the first four bullets: https://www.graalvm.org/latest/reference-manual/native-image/native-code-interoperability/ffm-api/ (the "latest" docs are for 25.5).

- **Status**: "Support for the Foreign Function and Memory API in Native Image is enabled by default starting with GraalVM 25." Also "Native Image supports all foreign memory features." The LLVM backend does not support FFM.
- **Platforms** for downcalls and upcalls: Linux/x64, Windows/x64, macOS/AArch64, Linux/AArch64. macOS x64 was dropped after 25.0.1. https://www.graalvm.org/release-notes/JDK_25/
- **Lookup**: "Native Image supports all available symbol lookup methods, which are `SymbolLookup.loaderLookup()`, `SymbolLookup.libraryLookup()`, and `Linker.defaultLookup()`." But "the default lookup … is currently not supported in static executables."
- **Configuration**: every downcall and upcall descriptor must be listed under `"foreign"` in `reachability-metadata.json`. The tracing agent can generate it, and `--enable-native-access` is required. Direct upcalls to a named static method are "orders of magnitude faster."
- **Shared arenas**: `Arena.ofShared()` is implemented in GraalVM 25 (release notes above).
- **Static linking**: fully static needs musl, Linux x64; "Statically linking against glibc is not supported"; `--static-nolibc` gives mostly-static. https://www.graalvm.org/latest/reference-manual/native-image/guides/build-static-executables/ Linking libpq itself into the image and resolving it through FFM: UNVERIFIED, no primary source found.
- **Versions**: the latest release is 25.5.5.0.3 (2026-11-03), "based on OpenJDK 25.0.5.0.3". https://www.graalvm.org/release-notes/25.5/
- **Cadence**: "Starting with the 25.1 release line … innovation (feature) releases on a monthly cadence"; "The MAJOR number indicates the Java language specification baseline." The calendar lists only 25.x through February 2027, with no JDK 26 or 27 line. https://www.graalvm.org/release-calendar/
- **Conflict**: one search summary claimed a GraalVM for JDK 26; the calendar does not show it. UNVERIFIED. Oracle's "Detaching GraalVM from the Java Ecosystem Train" post returned 403, so I could not read it.
- **JEP 491 in native image**: UNVERIFIED; the substratevm changelog has no entry for it. https://raw.githubusercontent.com/oracle/graal/master/substratevm/CHANGELOG.md

## c) Existing clients

| | Vert.x pg-client `vertx-sql-client@2ea14db` (5.3.0-SNAPSHOT) | r2dbc-postgresql `@d913c4f` (1.2.0 snapshot) | pgjdbc `@9c6eeaa` (baseline) |
|---|---|---|---|
| Pipelining | Yes, default limit 256 (`index.adoc:95-108`) | UNVERIFIED, not claimed in README | Batches only, with a 64 KB deadlock guard (`QueryExecutorImpl.java:609-656`) |
| Binary | Yes (`DataFormat`, `RowResultDecoder`) | Yes, `forceBinary` | `binaryTransfer=true` |
| Statement cache | `preparedStatementCacheMaxSize` | `preparedStatementCacheQueries` | `prepareThreshold=5`, cache 256 |
| SCRAM / channel binding | SCRAM-SHA-256 and -PLUS; disable/prefer/require | SCRAM; `channelBinding` | `channelBinding=prefer` |
| TLS | sslmode, direct negotiation (PG17) | six SSL modes, direct handler | `sslNegotiation` |
| GSS | No: throws "Authentication type … is not supported" (`PgDecoder.java:417-423`) | No handler (password, SASL, trust only) | Yes (`gssEncMode`) |
| Multi-host | Not found in docs | `failover` protocol, `targetServerType` | `targetServerType` |
| Replication | None found | Logical decode | Not checked |
| COPY | None found | `PostgresqlCopyIn` | Not checked |
| LISTEN/NOTIFY | Yes | Yes | Not checked |
| Protocol | Sends 3.0 (`PgEncoder.java:221-223`) | Not checked | "currently only version 3 is supported" (`PGProperty.java:579`) |
| Native image | No metadata in repo | Ships `reflect-config.json` | Not checked |
| Virtual threads | UNVERIFIED | UNVERIFIED (Reactor) | `synchronized` replaced by `ReentrantLock` (CHANGELOG, PR #2635) |

- **pgjdbc-ng** (`@66f35ad`, last commit 2024-06-21): a Netty-based JDBC driver (`jdbc:pgsql://`, `PGDataSource`). Low activity.
- **postgres-async-driver** (PgAsync, `@efd7f1f`): last commit 2019-03-11. Dormant.
- **Java libpq-over-FFM projects**: none of substance found. GitHub repository search for `libpq language:java` returned three unrelated or trivial repos, then rate-limited. Treat "no prior art" as likely, not proven.

## d) What libpq provides

- **Connection parameters in the PG18 docs**: `require_auth`, `channel_binding`, `gssencmode`, `sslnegotiation`, `sslcertmode`, `sslcrl`, `ssl_min_protocol_version`, `gssdelegation`, `target_session_attrs` (read-write, primary, prefer-standby…), `load_balance_hosts`, `oauth_issuer`. https://www.postgresql.org/docs/18/libpq-connect.html
- **Protocol 3.2**: "The default is to use version 3.0 … unless the connection string specifies a feature that relies on a higher protocol version." 3.2 brings 256-bit cancel keys.
- **PG18 additions**: OAuth (needs libcurl), `sslkeylogfile`; MD5 passwords are deprecated. https://www.postgresql.org/docs/18/release-18.html
- **Pipeline mode**: "introduced in PostgreSQL 14, it is a client-side feature which doesn't require special server support." Also: "It is best to use pipeline mode with libpq in non-blocking mode. If used in blocking mode it is possible for a client/server deadlock to occur." https://www.postgresql.org/docs/18/libpq-pipeline-mode.html
- **Async API**: "a main loop that uses `select()` or `poll()` … on the file descriptor identified by `PQsocket`. When the main loop detects input ready, it should call `PQconsumeInput`"; after sending, loop on `PQflush`. https://www.postgresql.org/docs/18/libpq-async.html
- **Avoiding pinning (my inference, not a sourced fact)**: non-blocking libpq calls return quickly, so pinning lasts microseconds. The wait must then happen outside native code, for example a platform-thread poller calling `poll`/`epoll` on `PQsocket` and unparking virtual threads. I did not verify whether a JDK `Selector` can register a foreign file descriptor.
- **Audit points**: UNVERIFIED from primary sources. libpq puts TLS on OpenSSL and adds a native component to the patching and SBOM scope; pure Java puts TLS and SCRAM on JSSE/JCA.

## e) Benchmarks

- **Python**: asyncpg (own binary protocol) claims "on average, 5x faster than psycopg3" (libpq). https://github.com/MagicStack/asyncpg The 2016 write-up attributes it to binary I/O, per-statement codec caching and buffer management, against psycopg2's text format that "necessitates a non-trivial amount of parsing." It is vendor-run. https://www.geldata.com/blog/m-rows-s-from-postgres-to-python
- **Node**: pure-JS Postgres.js is 4.3–7.4x faster than pg-native (libpq), and pg is roughly equal to pg-native, on trivial selects with Node 12 and PG 12.6. The README adds that "time spent by the client library is negligable compared to the query time itself." https://github.com/porsager/postgres-benchmarks The node-postgres docs say "the pure JavaScript driver is plenty fast." https://node-postgres.com/features/native
- **Rust**: tokio-postgres pipelines by default, "minimizing time spent by one side waiting." https://github.com/sfackler/rust-postgres/blob/master/tokio-postgres/src/lib.rs Numbers against diesel/libpq: UNVERIFIED, forum anecdotes only.
- **Go**: the pgx README says only "The pgx interface is faster" and that binary format "allows for much quicker encoding/decoding." https://github.com/jackc/pgx
- **Where the time goes**: round trips (pipelining), text versus binary decoding, and row materialisation at the language boundary. No source shows libpq's C parsing as a decisive advantage.

## Part 2: typed SQL ergonomics

| Tool | Result type | Build-time validation | Nullability |
|---|---|---|---|
| jOOQ | Generated tables and records; DSL-typed | Schema from live JDBC, `DDLDatabase` (parsed scripts), JPA or XML; plain-SQL string checks UNVERIFIED. https://www.jooq.org/doc/latest/manual/code-generation/codegen-configuration/ | UNVERIFIED |
| sqlc | Generated per-query structs | Parser plus schema files by default ("does its best… for more advanced queries sqlc might not have enough information"); optional managed database. https://docs.sqlc.dev/en/latest/howto/managed-databases.html | From schema; join inference UNVERIFIED |
| SQLDelight | Kotlin `Queries` class per `.sq` file | Own dialect parser over `.sq`/`.sqm` files, no database. https://sqldelight.github.io/sqldelight/latest/jvm_postgresql/ | From `NOT NULL` in the schema; depth UNVERIFIED |
| Jdbi SqlObject | Method return type plus mappers | None found; the "experimental" `jdbi3-generator` only removes proxies, and native image needs metadata. https://jdbi.org/ | None |
| Doma | DAO method return type | Annotation processor validates "the existence of SQL files and the grammar of SQL directives"; no database. https://docs.domaframework.org/en/latest/annotation-processing/ | None from the database |
| sqlx `query!` | Anonymous struct | Live database via `DATABASE_URL`, or offline `.sqlx` cache with `cargo sqlx prepare --check` | Inferred from `NOT NULL`; expressions treated as nullable; joins can be wrong, giving a runtime `UnexpectedNull`; `col!` / `col?` overrides. https://docs.rs/sqlx/latest/sqlx/macro.query.html |

- sqlc's Kotlin generator is Beta; the Java one is a community plugin, also Beta. https://docs.sqlc.dev/en/latest/reference/language-support.html
- Manifold SQL: not verified.
- Praise and complaints: UNVERIFIED, no primary sources collected. The documented pain points are sqlx's need for a live database or a committed cache, sqlc's weaker inference without a database, and nullability across joins everywhere.

## Verdict inputs

**For staying on libpq/FFM**
1. libpq already has the auth and TLS surface that both pure-Java clients lack in part: GSS, `require_auth`, OAuth, protocol 3.2, `target_session_attrs`, `load_balance_hosts`. Vert.x throws on GSS and sends 3.0 only.
2. Pipeline mode and the non-blocking API exist and are documented, so pinning can be kept to short non-blocking calls.
3. FFM is on by default in GraalVM 25 on all four target platforms, with agent-generated metadata and shared arenas.

**For pure Java**
1. Native and FFM frames pin on JDK 25, 26 and 27, and no change is planned in any JEP I found. Pure-Java socket I/O unmounts.
2. Native image is weaker with libpq: fully static needs musl on Linux x64, `defaultLookup` is unsupported in static executables, and static-linking libpq is unverified. GraalVM also stays on a JDK 25 baseline.
3. The published benchmarks have pure-language drivers matching or beating libpq wrappers, with gains from pipelining and binary decoding. Vert.x and r2dbc show the protocol core is tractable in Java.