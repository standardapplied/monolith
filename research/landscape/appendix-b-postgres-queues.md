# Postgres-backed queues: landscape for a small Java queue module

Clones are under `/tmp/claude-1000/-home-dev-workspace/4aeae526-3b99-4092-be1e-8a91ce730241/scratchpad/research-queues/<owner>_<repo>`; "@" below is the short commit read on 2026-11-21. Nothing was built or run.

## Comparison

| System (version @ commit) | Claiming | Recovery | Wakeup | Scheduling | Uniqueness / limits | Cleanup | License |
|---|---|---|---|---|---|---|---|
| **db-scheduler** 17.1.0 @8412e26 | One table. Default `fetch` = select + optimistic `version` update; opt-in `lock-and-fetch` CTE with `FOR UPDATE SKIP LOCKED` | Heartbeat 5 m × 6 missed, then `DeadExecutionHandler` | Poll 10 s; local hint only | Delayed + recurring; PK `(task_name, task_instance)` stops double fire | PK only; priority opt-in | Row deleted or rescheduled on completion | Apache-2.0 |
| **JobRunr** 9.0.5 @bf1595e | `... from jobrunr_jobs where state = :state` + `FOR UPDATE SKIP LOCKED`, then versioned save | Server heartbeat table | Poll 15 s | Delayed + recurring table | Pro: mutexes, rate limits, priority queues | Timed delete of succeeded jobs | LGPL-3 or commercial; Pro €850/cluster/month |
| **Quartz JDBC** 2.5.2 @741ccc3 | Global row lock: `SELECT * FROM QRTZ_LOCKS ... FOR UPDATE`; 11 tables | Cluster check-in 7.5 s | Poll | Cron triggers, misfire threshold 60 s | Not read | Not read | Not checked |
| **Spring Modulith** 2.2.0-RC1 @c6ff65b | None: an `event_publication` registry, no competing-consumer claim | Staleness monitor (off by default); resubmit API | None | None | None | Completion mode update / `DELETE` / `ARCHIVE` | Not checked |
| **River** 0.51.2 @1f19003 | CTE + SKIP LOCKED, `ORDER BY priority, scheduled_at, id` | Leader rescuer: `running` past 1 h default | NOTIFY + 1 s poll; `PollOnly` | Leader-inserted periodic, schedule in memory | Partial unique index + state bitmask | Leader deletes: completed 24 h, discarded 7 d | MPL-2.0; Pro $125/month |
| **graphile-worker** 0.18.0 @b4f1b41 | CTE + SKIP LOCKED over a partial index on `is_available` | `locked_at` older than 4 h | NOTIFY + 2 s poll | Cron with backfill, `known_crontabs` lock table | `job_key`; serial named queues | Delete on success | MIT |
| **pg-boss** 12.39.0 @d550aaf | CTE + `FOR UPDATE OF j SKIP LOCKED`, `PARTITION BY LIST (name)` | `expireInSeconds`, optional heartbeat, attempt fence | NOTIFY + poll | Cron and RFC 5545 rules | Six queue policies via partial unique indexes; group concurrency | `deleteAfterSeconds`, retention | MIT |
| **pgmq** 1.13.2 @51468f6 | CTE + SKIP LOCKED per queue table, `ORDER BY msg_id` | Visibility timeout `vt` | Poll; opt-in throttled NOTIFY | Delay only | None; FIFO groups | Delete or move to archive table; pg_partman drops partitions | PostgreSQL |
| **Oban** 2.24.2 @a1b7d9a | CTE + SKIP LOCKED, `priority, scheduled_at, id` | Lifeline: `executing` past 60 min | Insert trigger NOTIFY + 1 s staging | Leader-inserted cron | Advisory xact lock (OSS); Pro: global/rate limits | Pruner | Apache-2.0; Pro $150/month |
| **Solid Queue** 1.7.2 @b9c646a | Separate `ready_executions` table; SKIP LOCKED then move to `claimed_executions` | Process heartbeat 60 s, dead after 5 min | Poll 0.1 s | Separate scheduled table; recurring dedup by unique `(task_key, run_at)` | Semaphores + blocked table; pauses | Finished jobs cleared after 1 day | MIT |
| **Que** 2.4.1 / **GoodJob** 4.24.1 | Session advisory locks (`pg_try_advisory_lock`) | Lock dies with the session | NOTIFY + poll | GoodJob: cron | GoodJob: concurrency keys | — | Not checked |

Sources for the table:
- **db-scheduler**: `db-scheduler/src/test/resources/postgresql_tables.sql`, `.../jdbc/PostgreSqlJdbcCustomization.java`, `README.md`, `docs/performance.md`.
- **JobRunr**: `core/.../storage/sql/common/JobTable.java`, `DefaultSqlStorageProvider.java`, `BackgroundJobServerConfiguration.java`, `License.md`, https://www.jobrunr.io/en/pricing/.
- **Quartz**: `quartz/.../jdbcjobstore/StdRowLockSemaphore.java`, `JobStoreSupport.java`, `tables_postgres.sql`.
- **Spring Modulith**: `spring-modulith-events-jdbc/.../schemas/v2/schema-postgresql.sql`, `src/docs/antora/modules/ROOT/pages/events.adoc`.
- **River**: `riverdriver/riverpgxv5/internal/dbsqlc/river_job.sql`, `migration/main/*.up.sql`, `client.go`, `internal/maintenance/job_rescuer.go`, `rivershared/riversharedmaintenance/river_shared_maintenance.go`, https://riverqueue.com/pro.
- **graphile-worker**: `src/sql/getJobs.ts`, `sql/000011.sql`, `website/docs/{performance,faq,cron,admin-functions}.md`.
- **pg-boss**: `src/plans.ts`, `docs/api/jobs.md`, `README.md`.
- **pgmq**: `pgmq-extension/sql/pgmq.sql`, `docs/partitioned-queues.md`.
- **Oban**: `lib/oban/engines/basic.ex`, `lib/oban/lifeline.ex`, `guides/advanced/{scaling,troubleshooting}.md`, `guides/learning/periodic_jobs.md`, https://oban.pro/pricing.
- **Solid Queue**: `lib/generators/solid_queue/install/templates/db/queue_schema.rb`, `app/models/solid_queue/ready_execution.rb`, `README.md`.
- **Que / GoodJob**: `que/lib/que/poller.rb`; `good_job/README.md`, `app/models/good_job/job.rb` (a `lock_type` of advisory / skiplocked / hybrid exists; I did not trace it).

River now ships an in-tree Java 21 client and worker runtime (`java/`, `com.riverqueue:river:0.4.1`, same schema). It is the closest direct competitor to your module.

The canonical claim shape, from River (`river_job.sql`):

```sql
WITH locked_jobs AS (
  SELECT * FROM river_job
  WHERE state = 'available' AND queue = @queue AND scheduled_at <= now()
  ORDER BY priority ASC, scheduled_at ASC, id ASC
  LIMIT @max_to_lock FOR UPDATE SKIP LOCKED)
UPDATE river_job SET state = 'running', attempt = river_job.attempt + 1, ...
FROM locked_jobs WHERE river_job.id = locked_jobs.id RETURNING river_job.*;
```

pgmq's is the same with `WHERE vt <= clock_timestamp() ORDER BY msg_id` and `SET vt = clock_timestamp() + interval, read_ct = read_ct + 1`.

## Published throughput

- **graphile-worker**: about 183,000 jobs/s with batching (24 concurrent jobs, `localQueue.size` 500) against about 15,600 without. The gap is the per-job round trips. Hardware not stated in the section read. (`website/docs/performance.md`)
- **River**: about 46k jobs/s, 8-core M2 MacBook Air, 2,000 goroutines, 1M no-op jobs; "throughput will depend on database size and IO". (https://riverqueue.com/docs/benchmarks)
- **db-scheduler**: 10,600–11,840 executions/s with `lock-and-fetch` against 2,000–4,000 with `fetch`; GCP Postgres 4–8 cores, four scheduler VMs. Throughput "did not scale with postgres instance-size, so bottleneck is somewhere else". (`docs/performance.md`)
- **JobRunr, Oban, pgmq, Solid Queue, pg-boss**: UNVERIFIED. The JobRunr performance page returned 404 and I found no primary numbers in the other repos.

## Ideas worth taking (ranked)

1. **Attempt fence on completion.** pg-boss matches settle calls on `id:retry_count`, so a worker whose lease lapsed cannot complete or fail the newer attempt (`plans.ts`, "The attempt fence (#925)"). Any lease-based design has this hole; check that yours fences on attempt as well as id.
2. **Keep the claim index over claimable rows only.**
   - graphile-worker: stored generated column `is_available` and a partial index `(priority, run_at) include (id, ...) where is_available`.
   - Solid Queue: a physically separate ready table.
   - pg-boss: `job_i11 ... WHERE state < 'active' AND NOT blocked`.
   
   This is the main defence against index bloat degrading the claim query.
3. **Ship per-table autovacuum settings and a dead-tuple check.** Oban's scaling guide gives exact `ALTER TABLE` values (`autovacuum_vacuum_scale_factor = 0.02`, `cost_delay = 1`, ...) and says to watch `n_dead_tup`. A README section costs no code.
4. **Poll-only mode plus throttled NOTIFY.**
   - River's `PollOnly` exists for PgBouncer transaction pooling.
   - pgmq throttles NOTIFY to one per 250 ms per queue via a small table.
   - Oban documents `insert_trigger: false` for busy queues.
   - River 0.51 added once-a-minute reconciliation because notifications sent during a listener reconnect are lost.
5. **Per-key ordering that survives batching.**
   - graphile-worker dedupes a batch to one job per named queue.
   - pg-boss `key_strict_fifo` uses a partial unique index on `(name, singleton_key)` for active/retry/failed, plus a `NOT EXISTS` blocker.
   - pgmq takes `pg_try_advisory_xact_lock(hashtextextended(group, 0))` and has a round-robin read across groups, which gives fairness per tenant.
6. **Uniqueness as one partial unique index.** River uses `river_job (unique_key) WHERE ... river_job_state_in_bitmask(unique_states, state)`. It works for bulk inserts and replaced an earlier advisory-lock design; Oban OSS still uses the advisory lock and advises limiting its use.
7. **Batched completion.** graphile-worker's 12× gain comes from batching fetch and complete. This matters only above a few thousand jobs/s.
8. **Recurring dedup by unique `(task_key, run_at)`**, inserted in the enqueue transaction (Solid Queue). It needs no leader election. River and Oban use a leader, and River documents skipped runs on handoff (https://riverqueue.com/docs/periodic-jobs).
9. **Retention by partition drop.** pgmq uses pg_partman with a `retention_interval`, which avoids DELETE and vacuum entirely. Probably too heavy for 870 lines.
10. **Queue pause/resume.** River uses a `river_queue` table and Solid Queue a `solid_queue_pauses` table; each is one table and one predicate.

Transactional completion, which you already have, is offered by River as `JobCompleteTx`: "A successful commit guarantees that the job will never rerun" (https://riverqueue.com/docs/transactional-job-completion). JobRunr sells its transaction plugin as Pro-only. Your outbox enqueue plus same-database exactly-once is at parity with the best here.

## Known traps

- **NOTIFY takes a global lock at commit.** It takes an `AccessExclusiveLock on object 0 of class 1262`, "effectively serializing all commits"; this caused three outages with "tens of thousands of simultaneous writers". The post says a later Postgres commit fixed it; I could not confirm which release. (https://www.recall.ai/blog/postgres-listen-notify-does-not-scale)
- **The xmin horizon defeats SKIP LOCKED.** Postgres 18, 800 jobs/s, overlapping 120 s analytics queries: 155,000 backlog, lock time over 300 ms, 383,000 dead tuples. SKIP LOCKED "did not affect MVCC degradation", and timeouts do not catch overlapping short queries. (https://planetscale.com/blog/keeping-a-postgres-queue-healthy; original analysis at https://brandur.org/postgres-queues)
- **Your own stats queries pin the horizon.** pg-boss backs off its queue-stats aggregate for two autovacuum naptimes for this reason (`plans.ts`, "MONITOR_PIN_BUDGET_RATIO").
- **`LIMIT` in an IN-subquery can update more rows than the limit.** The planner may re-run it per row; use a CTE. Both Oban (`basic.ex`, "optimization fence") and db-scheduler (`PostgreSqlJdbcCustomization.java`) document this.
- **PgBouncer transaction pooling disables LISTEN/NOTIFY.** Oban falls back to every queue polling (`troubleshooting.md`); graphile-worker has no poll-only option (`faq.md`); River advises direct or session-pooled connections for the runtime (https://riverqueue.com/docs/pgbouncer).
- **Naive per-key locking collapses under stuck jobs.** graphile-worker measured about 40 jobs/s against 843 with queue rows locked up front, with 100,000 stuck jobs (`getJobs.ts`).
- **Timeout-only rescue is slow and can double-run.** Defaults are 1 h (River, Oban) and 4 h (graphile-worker), and a live slow job gets rescued. Solid Queue tracks liveness per process, so "a single stuck job can remain claimed" (`README.md`).
- **A global scheduler lock serialises the cluster.** Quartz takes `SELECT ... FOR UPDATE` on `QRTZ_LOCKS`, so every node queues behind one row.

Not checked from a primary source: licences for Quartz, Spring Modulith, Que and GoodJob; Oban Web licensing; how JobRunr and pg-boss stop cron double firing; pg-boss default polling interval.