# Live-query landscape vs. WAL-driven precise re-execution

Source numbers in brackets refer to the list at the end. Quotes marked † I checked against raw page or repo text; the rest came through a summarising fetch tool, so re-check their wording before publishing.

## Comparison

| System | Update mechanism | Query shapes | Finding affected subscriptions | Auth | Client |
|---|---|---|---|---|---|
| Electric | Logical replication appended to per-shape logs; clients tail over HTTP | Single table + `where`; subqueries in `where`; no joins or aggregates [2] | Internal index for `field = const`/`IN`; other clauses evaluated per shape per change [2] | Your HTTP proxy or shape-scoped tokens; RLS not mentioned [4] | Log of row ops; writes not prescribed [1] |
| Zero | Logical replication into a SQLite replica; IVM: "hydrate once, then incrementally push diffs" [6] | ZQL only: `related`, `exists`, `count/sum/avg/min/max`, restricted `groupBy` [7]† | IVM operator pipeline per query | Filters in server-side query functions; "does not have (or need) a first-class permission system like RLS" [8] | Normalised store, optimistic writes, read-only offline [9] |
| Convex | Re-execute the query function | Arbitrary deterministic TypeScript over its own DB | Read sets matched in one walk of the transaction log [10] | `ctx.auth` in function code [11] | Pushed results, optimistic updates [12]† |
| InstantDB | WAL to "topics", mark queries stale, refresh [13][14]† | InstaQL (nested relational) on a triple store | Topic match in a tree index; "version zero ... was very inefficient" [13] | CEL rule run per returned object [15] | Triple store, optimistic, offline |
| PowerSync | Logical replication into pre-computed buckets | Sync Streams SQL subset; limits UNVERIFIED | Bucket parameters | Auth parameters, e.g. `auth.user_id()` [16] | SQLite, upload queue, offline |
| Supabase Postgres Changes | Poll the slot, per-subscriber RLS check, push row events [17][18]† | One table, `AND`-only filters, no joins | Subscription IDs appended per WAL record | RLS, impersonating each subscriber [19] | Row events only |
| Hasura | Interval poll (default 1 s), multiplexed refetch [20][21]† | Any GraphQL-to-SQL query | None; all are refetched each interval | Rules compiled into the SQL | Pushed results |
| PostGraphile v4 | Logical decoding (wal2json), re-run the whole query, 500 ms throttle [22] | Any GraphQL query; views, functions and computed columns not tracked | Per-query table/row dependencies | RLS through the re-run | Pushed results |
| Meteor | Poll-and-diff, then oplog tailing [23]† | Mongo selectors; no joins | Server-side reimplementation of the query matcher | Publish functions | Minimongo, optimistic |
| Materialize / Feldera / RisingWave / pg_ivm | True IVM | Broad SQL; pg_ivm restricted (no aggregates with outer joins) [24]† | Dataflow or triggers | n/a | Diff stream (`SUBSCRIBE`) [25] |

## Lessons from post-mortems

- **Hasura rejected exactly this design.** "WAL: Reliable stream, but LR slots are expensive which makes horizontal scaling hard, and are often not available on managed database vendors. Heavy write loads can pollute the WAL and will need throttling at the application layer." [20]†
- **Hasura on mapping changes to queries.** It "becomes intractable for anything complicated (say the query uses `'status' ILIKE 'failed_%'`). The declarative permissions can also sometimes span across tables." And: "unless the write throughput is very small, you'll end up throttling/debouncing events over an interval anyway." [20]†
- **Hasura on per-user auth.** "Even though the queries are the 'same', since the authorization rules create different session variables, independent fetches are required for each client." Its fix was one SQL statement joined to a relation of per-client variables. Result: "At 1 million live queries, Postgres is under about 28% load with peak number of connections being around 850." [20]†
- **Supabase on RLS.** "Postgres Changes authorizes every event against each subscriber. When you make a single change to a table with 100 subscribed users, Realtime performs 100 authorization checks — one per user — so throughput scales with the number of subscribers, not the write rate. Changes are also processed on a single thread to preserve their order, which means larger compute add-ons don't meaningfully increase Postgres Changes throughput." [17]†
  - Published ceiling with RLS: about 3,000–4,000 messages/s at any instance size, against 32,000–50,000 without. [26]
  - They advise Broadcast above about 3,000 subscribers on the same changes. [17]
  - RLS is not applied to DELETE events. [17]
- **PostGraphile, the closest architectural twin.** "Live queries are a lot more expensive than regular subscriptions." It warns of thundering herds, advises against live queries for very large deployments, and suggests a dedicated decoding server beyond a few instances. [22]
- **Meteor.** Poll-and-diff cost "is proportional to the poll frequency and to the size of each query result". Oplog tailing then required understanding selectors "at a much deeper level", with unsupported shapes falling back to polling. [23]† The current guide says oplog tailing "has some severe limitations that especially impact performance". [27]† The claim that every app server processes every write appears only in forum posts; the official tuning post returned 403, so treat it as UNVERIFIED.
- **Electric.** The team "often picked the more complex solution from the design space"; "the complexity of the stack has provided a wide surface for bugs". It cites Gall's law, and notes simpler options like RLS would have suited many apps instead of its own rule system. [1]
- **Electric numbers.** Indexed clauses hold about 5,000 row changes/s regardless of shape count. Non-indexed: "throughput is inversely proportional to the number of shapes" (1,400/s at 10 shapes, 140/s at 100). [2]
- **Convex.** Subscriptions are precise only if a query's "return value is fully determined by its arguments and database reads". [10] Read sets come from the engine, not from static analysis.

## Replication-slot operations: verified facts

- **WAL retention.** Slots "will prevent removal of required resources even when there is no connection using them ... In extreme cases this could cause the database to shut down". [28]
- **Caps.** `max_slot_wal_keep_size` defaults to -1 (unlimited); `max_replication_slots` and `max_wal_senders` default to 10. [29] `idle_replication_slot_timeout` is described by PowerSync as Postgres 18+. [29][30]
- **Vendor advice.** Electric recommends a 10–50 GB cap. On breach, "Electric will detect this, drop all shapes, and recreate the slot", and clients get 409 and resync, a "temporary spike in load"; this is "generally preferable to filling your disk". [5] PowerSync restarts replication "from scratch". [30]
- **Duplicates.** After a crash a slot "might return to an earlier LSN"; clients must tolerate re-delivery. [28]
- **Failover.** Slots survive only with `failover = true`, `sync_replication_slots`, a physical slot, `hot_standby_feedback`, and preferably `synchronized_standby_slots`, which adds latency. [28] Debezium dates this to PG17; on 15 and earlier slots are not propagated. [31]
- **Large transactions.** Without streaming, changes are "only passed to the output plugin at commit", spilling to disk; with streaming, blocks begin once `logical_decoding_work_mem` (64 MB) is exceeded. [32][33]
- **DDL.** "The database schema and DDL commands are not replicated." [34] Electric invalidates every shape on the table. [2] Zero does a full reset without event triggers. [35]
- **Temporary slots.** Supabase Realtime uses one (no retention risk, no replay after disconnect). [18]† Instant's source has both kinds; which runs in production is UNVERIFIED. [14]†
- **Decode-before-visible.** Supabase documents that with a synchronous standby "a change can be decoded before its row is visible". [18]† This matters directly to any design that re-queries on a WAL event.

Managed services:

| Service | Verified | Not verified |
|---|---|---|
| RDS | Slot sync from PG17, documented for read replicas [36] | Multi-AZ behaviour |
| Aurora | No logical decoding from read replicas [37] | Slot survival on failover |
| Cloud SQL | Failover slots need PG17+, Enterprise Plus and a cross-region DR replica [38] | Regular HA failover |
| Azure | PG16 and earlier need `pg_failover_slots`; 17+ native sync [39]† | |
| Neon | Removes slots inactive about 40 h; limits fixed at 10; subscriber blocks scale-to-zero [40] | |
| Supabase | Per Zero's docs, HA promotion "would orphan Zero's replication slot" [35] | Slot limits, default cap |
| AlloyDB | Electric lists it as supported [3] | Failover behaviour |

Debezium also states that RDS and Cloud SQL replicate slots through disk replication. [31]

## Assessment of WAL-driven precise re-execution

**Sound**
- Re-execution avoids the IVM correctness burden that sank Hasura's incremental attempt and restricts pg_ivm.
- It supports arbitrary SQL and keeps RLS as the single authority. PostGraphile chose re-run for the same reason: it keeps permissions and pagination correct. [22]
- Compile-time invalidation rules are the Convex and Instant idea made static.
- Commit-ordered LSNs make "never older than my write" achievable by tagging each result with the LSN it reflects. That is my inference; no surveyed vendor documents it.

**Where it will hurt**
- **Predicate precision.** Rules will be exact for equality keys and coarse for ranges, `ILIKE`, functions, views and policies that span tables. Coarse rules degrade towards table-level invalidation.
- **Hot rows.** Cost is subscribers × query cost per write. One write to a row inside 10k users' joins means 10k RLS-scoped executions. Supabase's ceiling comes from a cheaper per-subscriber check than that.
- **RLS blocks multiplexing.** Identical SQL under different users cannot share a result, and Hasura's batch trick requires auth compiled into the SQL instead of session-scoped RLS.
- **Large transactions.** They arrive as one burst at commit and must be collapsed to one re-execution per subscription.
- **Slots.** Expect disk risk on stall, loss on failover before PG17, uneven managed support, and one tailer process as an ordering bottleneck.
- **Results only.** No client store means full payloads on every update unless you diff server-side, which is Meteor's poll-and-diff cost again.

**Proven mitigations**
- Share one execution among subscribers with the same query, parameters and auth context (Convex cache [11]).
- Debounce per subscription (PostGraphile 500 ms; Hasura 1 s, batch of 100 [21]†).
- Group re-execution by parameter in one statement (Hasura).
- Index equality predicates and bound the rest (Electric).
- After a slot gap or DDL, invalidate everything and refetch (Electric, PowerSync, Zero).
- Cap `max_slot_wal_keep_size`, alert on retained WAL, and use heartbeats for idle databases (Debezium [31]).
- Use failover slots on PG17+.

**Verdict.** The direction is sound for moderate fan-out, roughly PostGraphile's envelope with better precision. It is not a path to 100k+ subscribers on hot data unless auth can be folded into batched SQL.

## Sources

1. https://electric.ax/blog/2024/07/17/electric-next
2. https://electric.ax/docs/guides/shapes and https://electric.ax/docs/reference/benchmarks
3. https://electric.ax/docs/guides/deployment
4. https://electric.ax/docs/guides/auth
5. https://electric.ax/docs/guides/troubleshooting
6. https://zero.rocicorp.dev/docs/self-host
7. https://zero.rocicorp.dev/docs/zql
8. https://zero.rocicorp.dev/docs/auth
9. https://zero.rocicorp.dev/docs/when-to-use and https://zero.rocicorp.dev/docs/sync
10. https://stack.convex.dev/how-convex-works
11. https://docs.convex.dev/understanding/convex-fundamentals/functions
12. https://docs.convex.dev/client/react/optimistic-updates
13. https://www.instantdb.com/essays/architecture
14. github.com/instantdb/instant @15358ad: `server/src/instant/reactive/invalidator.clj`, `server/src/instant/jdbc/wal.clj`
15. https://www.instantdb.com/docs/permissions
16. https://docs.powersync.com/sync/streams/overview and https://docs.powersync.com/architecture/consistency
17. https://supabase.com/docs/guides/realtime/postgres-changes
18. github.com/supabase/realtime @a247966: `lib/extensions/postgres_cdc_rls/replication_poller.ex`
19. https://github.com/supabase/walrus (README)
20. https://github.com/hasura/graphql-engine/blob/master/architecture/live-queries.md
21. https://hasura.io/docs/2.0/subscriptions/postgres/livequery/execution/
22. https://postgraphile.org/postgraphile/4/live-queries/
23. https://github.com/meteor/docs/blob/master/long-form/oplog-observe-driver.md
24. https://github.com/sraoss/pg_ivm (README)
25. https://materialize.com/docs/sql/subscribe/, https://docs.feldera.com/, https://docs.risingwave.com/get-started/intro
26. https://supabase.com/docs/guides/realtime/benchmarks
27. github.com/meteor/meteor, branch devel: `guide/source/performance-improvement.md`
28. https://www.postgresql.org/docs/current/logicaldecoding-explanation.html
29. https://www.postgresql.org/docs/current/runtime-config-replication.html
30. https://docs.powersync.com/configuration/source-db/postgres-maintenance
31. https://debezium.io/documentation/reference/stable/connectors/postgresql.html
32. https://www.postgresql.org/docs/current/logicaldecoding-streaming.html
33. https://www.postgresql.org/docs/current/runtime-config-resource.html
34. https://www.postgresql.org/docs/current/logical-replication-restrictions.html
35. https://zero.rocicorp.dev/docs/connecting-to-postgres
36. https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/Appendix.PostgreSQL.CommonDBATasks.pglogical.slot.synchronization.html
37. https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/AuroraPostgreSQL.Replication.Logical.html
38. https://docs.cloud.google.com/sql/docs/postgres/advanced-dr-logical-failover-slot
39. https://learn.microsoft.com/en-us/azure/postgresql/high-availability/concepts-high-availability
40. https://neon.com/docs/guides/logical-replication-neon

**Other gaps.** I found no primary Zero post describing its IVM design end to end, and no published per-subscription cost numbers for Convex, Instant, Zero or PowerSync at 10k–1M subscriptions. The two shallow clones sit under `/tmp/claude-1000/-home-dev-workspace/4aeae526-3b99-4092-be1e-8a91ce730241/scratchpad/research-live/`; nothing in them was executed.