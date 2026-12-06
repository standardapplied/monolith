# Adversarial review: live queries (monolith-reactive, WAL classes, monolith-helidon)

Reviewed at `d111e6a`. Scope: `monolith-reactive` (ReactiveHub, Invalidator, SlotMonitor), the WAL
classes in `monolith-runtime` (Wal, WalStream, PgOutput, WalChange, SlotHealth, PgInvalidate,
PgInvalidationRule), `monolith-helidon` (LiveQueryWsListener), `InvalidationEmitter` and its generated
rules, their tests, and the live-query docs.

**Verdict.** The promise "a subscriber is never left showing stale data" does not hold. 27 repro tests fail, each showing a way to leave a subscriber stale, stop the feed, or
generate a wrong rule; the database ones ran against PostgreSQL 18.7 with `wal_level=logical`. Most are silent: no exception, no event, no log line.

## How this was verified

- Worktree: `/tmp/claude-1000/-home-dev-workspace/4aeae526-3b99-4092-be1e-8a91ce730241/scratchpad/rv-reactive` (branch `review/reactive`, nothing committed).
- Repro tests (untracked, in the worktree). Each test asserts the property a live query must have, after
  a control assertion that the feed works. **A failing test is the finding.**
  - `monolith-reactive/src/test/java/monolith/pg/reactive/StaleReproTest.java`: 14 tests, 14 fail.
  - `monolith-codegen/src/test/java/monolith/pg/InvalidationParseReproTest.java`: 10 tests, 10 fail (9 are findings; `secondJoinConditionIsDropped` only over-invalidates and is not counted).
  - `monolith-helidon/src/test/java/monolith/pg/helidon/WsStaleReproTest.java`: 4 tests, 4 fail.
- Logs: `rv-reactive-run1.log` to `rv-reactive-run4.log` in the scratchpad directory above.
- "Generated rule" in the reactive repros means a hand copy of the exact generated shape
  (`WidgetsByBoxInvalidation`, `WidgetsByRegionInvalidation`), because no generated rule is on the
  reactive module's test classpath.
- The database container is removed. The worktree is left in place.
- To re-run, a private Maven repository is needed (see D21): on a clean checkout `mvn test` compiles
  the runtime tests with the processor published on Maven Central, not the one in the source tree.

Labels: **REPRODUCED** = a test failed as described. **READ-ONLY** = reasoning from the code, not run.

---

## Can a subscriber see stale data? Scenarios

| # | Scenario | Result | Defect |
|---|---|---|---|
| 1 | UPDATE moves a row from param A to param B, table has the DEFAULT replica identity | **Reproduced.** B is woken, A never | D1 |
| 2 | DELETE, DEFAULT replica identity | **Reproduced.** Nobody is woken | D1 |
| 3 | TRUNCATE (identity FULL) | **Reproduced.** Nobody is woken | D7 |
| 4 | Write to a partitioned table | **Reproduced.** WAL names the leaf (`rp_part_1`); the rule names the parent | D8 |
| 5 | Client param is a valid but non-canonical text form (uppercase uuid, `true`, `1.5` for `numeric(10,2)`, `EU` for `char(5)`, `07`) | **Reproduced.** The query returns the row; invalidation never matches. All five forms | D4 |
| 6 | The re-query fails once (pool exhausted, timeout, transient error) | **Reproduced.** Swallowed, never retried, slot confirmed past the change | D3 |
| 7 | The re-query runs before the commit is visible (synchronous replication waiting on a standby) | **Reproduced.** The subscriber's last result has 0 rows, the table has 1, no later wake | D5 |
| 8 | Re-query on a read replica that lags | Reasoned: possible. Nothing ties the re-query to the change's LSN | D5 |
| 9 | Joined-table change, pool role under forced RLS | **Reproduced.** The back-reference lookup returns no rows | D6 |
| 10 | Query shape the regex parser misreads (mixed-case or schema-qualified table, `JOIN x AS y`, `JOIN ... USING`, subquery in WHERE, `OR`) | **Reproduced.** A rule is generated without error and omits tables or conditions | D2 |
| 11 | One subscriber's listener blocks (slow WebSocket client) | **Reproduced.** Every other subscriber stops receiving | D9 |
| 12 | One listener throws an `Error` | **Reproduced.** The WAL thread dies, no event, feed dead until restart | D11 |
| 13 | A back-reference lookup fails deterministically (table renamed, permission, statement timeout) | **Reproduced.** 40 drop/reconnect cycles in 6 s, every query starved | D10 |
| 14 | Second process uses the same slot name and starts while the first is reconnecting | **Reproduced.** The first instance never receives a change again | D12 |
| 15 | Network path dies without a reset | Reasoned: stale for minutes; there is no receive timeout | D17 |
| 16 | Column or table renamed after the rule was compiled | Reasoned: direct rules silently return no params | D18 |
| 17 | Unchanged TOASTed param or join-key column, identity not FULL | Reasoned: `u` marker is parsed as "column absent", so nobody is woken | D1 |
| 18 | Aborted transaction | Not possible. pgoutput protocol 1 sends only committed transactions | |
| 19 | Multi-statement transaction; row changed twice in one transaction | Not possible under FULL: every row change is delivered at commit with old and new values | |
| 20 | Table created after the publication | Not possible: the publication is `FOR ALL TABLES` | |
| 21 | Back-reference lookup reads current state, not the state at the change's LSN | Not possible **only if** every table has identity FULL and the rule covers every table. Then any later change that breaks the lookup path is itself a change event that wakes the old param. With the DEFAULT identity it is scenario 2 | D1 |
| 22 | LSN confirmed before listeners ran | Not possible: listeners run inline, `confirm()` follows (`Invalidator.java:76-77`). But a listener failure counts as "ran" (scenario 6) | D3 |
| 23 | Subscribe, then a change lands during the initial query (WebSocket) | Not possible: the listener subscribes first and runs every query inside the per-session lock (`LiveQueryWsListener.java:103-105,120-122`) | |
| 24 | Lost slot (including PG 18 `idle_timeout` invalidation) | Not possible: checked that PG 18 reports `wal_status = lost` for `idle_timeout`; reconnect recreates and calls `invalidateAll` after the new slot exists | |
| 25 | Relation message or schema change mid-stream; large transaction | Not possible as a miss: the relation cache is replaced; protocol 1 does not stream, the server spools and sends at commit. Cost only | |
| 26 | Process crash mid-apply | Not possible as a miss: subscriptions die with the process | |

---

## Defects

Counts: **5 critical, 7 high, 7 medium, 3 low.**

### Critical

**D1. REPLICA IDENTITY FULL is assumed, never checked, never documented.**
`PgOutput.java:73-84` (old tuple optional), `PgOutput.java:86-99` (`n`/`u` → column absent),
`WalChange.java:20-22`, generated rules read one column by name.
- Scenario: `tasks` has the default identity. `UPDATE tasks SET board_id='B'` sends only the new tuple,
  so board A keeps showing the moved task. `DELETE` sends only the primary key, so `board_id` is absent
  and nobody is woken. A delete on a joined table loses its join key the same way.
- Evidence: REPRODUCED. `StaleReproTest.updateMovingARowBetweenParamsUnderDefaultReplicaIdentityWakesTheOldParam`
  → `board A lost a row but its subscriber was never woken; A fires=1`.
  `StaleReproTest.deleteUnderDefaultReplicaIdentityWakesTheSubscriber` → `a row of board A was deleted but nobody was woken; A fires=1`.
- The website docs never mention replica identity (`grep -ri "replica identity" website/` is empty).
  Only test fixtures and `examples/collab/.../collab-schema.sql:19` set it. The Relation message
  carries the identity setting and the parser discards it (`PgOutput.java:51`).
- Must guarantee: for every table a rule reads, the old values of every column the rule needs are in
  the stream, verified at start-up and on every Relation message; otherwise refuse to start or fall back
  to waking every subscriber of the affected queries. Never treat "column absent" as "no params".

**D2. The SQL-to-rule derivation is a regex parser that emits wrong rules without an error.**
`InvalidationEmitter.java:65-113`.
- Scenarios, all REPRODUCED by `InvalidationParseReproTest` (no compile error in any):

  | Test | SQL shape | Generated rule |
  |---|---|---|
  | `mixedCaseTableName` | `FROM Tasks` | `case "Tasks"`; WAL says `tasks`. Never matches |
  | `schemaQualifiedTable` | `FROM public.tasks t` | `case "public.tasks"`; the decoder drops the namespace (`PgOutput.java:49`). Never matches |
  | `joinWithAsAlias` | `JOIN boxes AS b ON ...` | only `widgets`; `boxes` changes ignored |
  | `joinUsing` | `JOIN boxes b USING (box_id)` | only `widgets` |
  | `subqueryInWhere` | `... AND EXISTS (SELECT 1 FROM members ...)` | only `tasks`; `members` ignored |
  | `disjunctionMakesTheParamColumnInsufficient` | `WHERE t.board_id = $1 OR t.pinned` | wakes only the row's own `board_id` |
  | `cte`, `joinWithoutAlias`, `subqueryInSelectList` | | no rule, only a compiler NOTE (see D22) |

- Also read-only: views and functions in FROM (WAL names base tables), `= $1` matching `$10`, a second
  parameter is ignored.
- Must guarantee: the rule is derived from the database's own parse of the query (dependencies from
  the plan or catalog), or from an explicit declaration. Any shape the derivation does not fully
  understand is a compile error or a table-level "wake every subscriber of this query" rule. A rule
  that covers a subset of the query's tables must be impossible to generate.

**D3. A failed re-query is swallowed and the change is acknowledged.**
`ReactiveHub.java:100-104` and `81-85` (catch `RuntimeException`, comment "a dead subscriber"),
`LiveQueryWsListener.java:119-127` (the query runs inside the same try as the send),
`Invalidator.java:76-77` (confirm follows unconditionally).
- Scenario: the pool is exhausted for 2 s while a change arrives. `runner.run` throws, the catch treats
  it as a closed socket, nothing is pushed, the slot advances. The client shows the old result forever.
- Evidence: REPRODUCED. `StaleReproTest.aFailedRequeryIsRetriedOrSurfaced` →
  `listener calls=1, reactive events=0, slot confirmed past the change=true`.
  `WsStaleReproTest.aFailedRequeryAfterAnInvalidationIsRetriedOrTheClientIsTold` →
  `sends=1, closed=null, runner calls=2`.
- Must guarantee: a subscription is either brought up to date or told it is not (retry with backoff,
  then close the subscription with an error the client sees). "Send failed" and "query failed" are
  different outcomes. A change is acknowledged only after every affected subscriber reached one of
  those two states.

**D4. Parameters are matched by raw string equality against Postgres text output.**
`ReactiveHub.java:57-63,94-97`; values come from `PgOutput.java:98-99`; the WebSocket param is used
as typed by the client (`LiveQueryWsListener.java:91,103`).
- Scenario: a client subscribes with an uppercase UUID. Postgres accepts it, the initial result is
  correct, the WAL carries lowercase, the bucket never matches.
- Evidence: REPRODUCED. `StaleReproTest.aParamTheQueryAcceptsIsAlsoMatchedByInvalidation` →
  `subscribers whose query returns the row but were never woken: [amount=1.5, code=EU, flag=true, n=07, owner=AAAAAAAA-0000-0000-0000-000000000001]`.
  The control (same row, canonical `7`) was woken.
- This also bites server-side callers: `Boolean.toString` gives `true` (WAL: `t`),
  `BigDecimal("1.5").toString()` gives `1.5` (WAL for `numeric(10,2)`: `1.50`). Read-only: `citext` and
  non-deterministic collations, timestamps (depend on the walsender's `TimeZone`).
- Must guarantee: subscription keys and change values are compared in one canonical typed form (decode
  both with the column's type, or canonicalize the param through the database at subscribe time).
  A param the query accepts must be a param invalidation matches.

**D5. The re-query can read a snapshot older than the change that triggered it.**
`Invalidator.java:76` → `ReactiveHub.apply` → listener re-queries on a pooled connection; nothing
relates the read to the change's LSN.
- Scenario: synchronous replication is on and the standby is slow. The walsender decodes the commit as
  soon as it is flushed locally and sends it; the committing backend is still waiting for the standby,
  so the transaction is not yet visible. The listener re-queries, sees the old data, pushes it. When the
  commit becomes visible there is no second event.
- Evidence: REPRODUCED with `synchronous_standby_names='ghost'`.
  `StaleReproTest.aRequeryTriggeredByACommitSeesThatCommit` →
  `the subscriber's last pushed result is older than the database; re-query results=[0], rows now=1`.
- Read-only: the same window exists without synchronous replication (commit record flushed, backend
  not yet removed from the proc array), only narrower. A runner that reads from a replica
  (`PgReplicaSet` exists in the runtime) has it for the whole replication lag.
- The guide's claim "the result a subscriber sees is always a consistent, current snapshot"
  (`live-queries.md:57-58`) is false.
- Must guarantee: the re-query's snapshot includes the commit that triggered it. Options: re-query on
  the primary and verify visibility (wait until `pg_current_snapshot()` no longer lists the xid, which
  pgoutput's Begin message carries), or schedule a second re-query. Never from a replica without an
  LSN wait.

### High

**D6. Back-reference lookups run without tenant or actor context, so forced RLS hides the rows.**
`PgInvalidate.java:22-32` leases a plain pooled connection.
- Scenario: `@Tenant` generates forced RLS on `current_setting('app.tenant')`
  (`PgTypeProcessor.java:645-652`). The hub's pool role is subject to it. A widget is inserted in an EU
  box; the lookup `SELECT b.region FROM boxes b WHERE b.id = $1` returns nothing.
- Evidence: REPRODUCED. `StaleReproTest.aJoinedTableChangeWakesTheSubscriberWhenThePoolRoleIsUnderForcedRls`
  → `a widget was added to an EU box but the back-reference lookup (no tenant context) resolved nothing`.
  Control: a change on the param table itself woke EU.
- Must guarantee: invalidation resolution runs with a role that sees every row, and that is checked at
  start-up; or resolution needs no database read (carry the param in the change, see "Worth keeping").

**D7. TRUNCATE is discarded.** `PgOutput.java:43` (`default -> null`).
- Evidence: REPRODUCED. `StaleReproTest.truncateWakesTheSubscriber` →
  `TRUNCATE emptied board A but nobody was woken`.
- Must guarantee: every message kind is either mapped to an invalidation or proven irrelevant. Truncate
  wakes every subscriber of every query that reads a listed relation. An unknown message kind is an
  error, not a skip.

**D8. Partitioned tables never match.** `Wal.java:52` creates the publication without
`publish_via_partition_root`.
- Evidence: REPRODUCED. `StaleReproTest.aPartitionedTableChangeWakesTheSubscriber` →
  `insert into partitioned rp_part woke nobody; WAL reported tables [rp_part_1]`.
- Must guarantee: relation identity is by OID resolved to the table the query names (partition root),
  schema included.

**D9. Listeners run inline on the single WAL thread; one blocked subscriber stalls all, and `close()` leaks the slot.**
`Invalidator.java:76`, `ReactiveHub.java:92-108`, `LiveQueryWsListener.java:120-122` (blocking
`session.send` under a lock, no timeout). The class comment calls this "built-in backpressure"
(`Invalidator.java:20-21`).
- Scenario: one browser stops reading. Its send blocks. No other subscriber gets another update, the
  slot retains WAL. On shutdown `close()` waits 15 s, then cannot drop the still-active slot.
- Evidence: REPRODUCED. `StaleReproTest.aBlockedListenerDoesNotStallOtherSubscribersOrLeakTheSlotOnClose` →
  `B woken while another subscriber blocks=false; close() took 20231 ms; slots left behind after close()=1`.
- Must guarantee: the WAL reader never waits on a subscriber. Per-subscriber delivery is bounded
  (latest-wins dirty flag, send timeout, disconnect the slow client). Shutdown always releases the slot.

**D10. One failing lookup wedges the whole feed in a replay loop.**
`PgInvalidate.java:26-27` throws → `Invalidator.java:78-82` treats it as a dropped stream → reconnect
→ the slot replays the same change → throws again.
- Evidence: REPRODUCED. `StaleReproTest.aFailingBackReferenceLookupDoesNotWedgeEveryOtherQuery` →
  `an unrelated query's subscriber is starved ... StreamDropped=40 StreamReconnected=39 in 6s; last error: ... relation "rp_boxes" does not exist`.
  Each cycle reports `gap=false` ("missed nothing"). WAL is retained the whole time.
- Must guarantee: a failure to resolve one rule degrades that rule to "wake every subscriber of the
  query", is reported as its own event, and never blocks other rules or the slot.

**D11. An `Error` from any listener kills the WAL thread silently.**
`Invalidator.java:73-89` catches only `RuntimeException`; the `finally` closes the stream; nothing is
emitted; `running` stays true.
- Evidence: REPRODUCED. `StaleReproTest.anErrorThrownByOneListenerDoesNotKillTheFeed` →
  `after one listener threw an Error, B is never woken again; reactive events=0, slot active=false`.
  The orphaned slot keeps retaining WAL until `close()`.
- Must guarantee: the feed thread cannot end without a terminal event and without every subscriber
  being told the feed is gone.

**D12. Two processes with one slot name: one of them goes permanently silent.**
`Invalidator.java:51-62` (constructor drops and recreates the slot), `118-132` (`ensureSlot` only checks
exists/lost), `100-115` (retries forever, no event per failed attempt).
- Scenario: both nodes use `"app_feed"` as in every doc example. If node 1 is attached, node 2 fails at
  start-up (`replication slot "rv_repro" is active`). If node 1 is in a reconnect backoff, node 2 drops
  and recreates the slot and attaches. Node 1 sees a healthy slot, reports nothing, and retries
  `START_REPLICATION` forever.
- Evidence: REPRODUCED. `StaleReproTest.aSecondInvalidatorOnTheSameSlotWhileTheFirstReconnectsDoesNotSilenceTheFirst`
  → `the first instance's subscriber is never woken again; events=[StreamDropped]`.
- Must guarantee: slot ownership is exclusive and detectable. A consumer that cannot attach within a
  bound tells its subscribers. A start-up never destroys a slot another live consumer owns.

### Medium

**D13. The WebSocket adapter cannot authenticate and cannot apply a per-subscriber context.** READ-ONLY.
`LiveQueryWsListener.java:57-59`: the `Authorizer` gets a `WsSession`, which exposes no headers,
cookies or principal; the class is final and does not implement `onHttpUpgrade`, where Helidon hands
over the request headers. `LiveQueryWsListener.java:46-48`: `QueryRunner.run(String param)` has no
session, so the re-query cannot set `PgSession` tenant/actor; the query runs with whatever the pool
role sees. Authorization is checked once at subscribe and never again, so a revoked user keeps
receiving pushes. There is no cap on sessions.
- Scenario: a tenant-A user sends `OrderSummary:<tenant B region>`. The only gate is an authorizer that
  has no credential to look at.
- Must guarantee: the subscription carries an authenticated identity from the upgrade request; the
  re-query runs under that identity's database context every time; authorization is re-evaluated on
  each push or on revocation.

**D14. SlotMonitor stops forever after one failed poll, and does nothing about what it finds.**
`SlotMonitor.java:48,52-67`: `scheduleAtFixedRate` cancels the task on the first exception, and
`lease().getOrThrow()` throws on any transient pool failure.
- Evidence: REPRODUCED. `StaleReproTest.slotMonitorKeepsPollingAfterOneFailedLease` →
  `one transient lease failure silently ended monitoring; health events in 1.5s=0`.
- Read-only: no thresholds, it only emits numbers. It is a no-op with no observer installed
  (`:53-55`). On a lost slot it emits an event and leaves recovery to the reader of the runbook, whose
  manual `Wal.recreate` + `invalidateAll` (`live-queries.md:112-116`) races the Invalidator's own
  recovery on the same slot.
- Must guarantee: monitoring survives failures and reports its own failure; lost-slot recovery has one
  owner.

**D15. First-query failure and fragmented frames in the WebSocket protocol.**
`LiveQueryWsListener.java:83-106`.
- Evidence: REPRODUCED. `WsStaleReproTest.aSubscriptionWhoseFirstQueryFailsIsRejected` (param
  `not-a-uuid` against the collab runner's `UUID.fromString`) → `sends=0, closed=null`: the socket stays
  open, subscribed, silent. `WsStaleReproTest.aFragmentedTextFrameSubscribesToTheWholeParam` →
  `expected: <[tenant-123]> but was: <[tenant-1]>`: the `last` flag is ignored, so a fragmented frame
  subscribes to a prefix of the param.
- Must guarantee: client input is validated against the query's parameter type before subscribing;
  every subscribe gets an explicit accept or reject.

**D16. Empty buckets are never removed; subscriptions are unbounded.** `ReactiveHub.java:65-71`.
- Evidence: REPRODUCED. `StaleReproTest.unsubscribedParamsDoNotAccumulate` → `expected: <0> but was: <10000>`.
  Each entry keeps a client-chosen string of up to 1,024 characters.
- Must guarantee: hub memory is proportional to live subscriptions.

**D17. No receive timeout on the replication connection.** READ-ONLY. `WalStream.java:53-74`,
`Pg.java:373-384`. If the path dies without a reset, `poll` returns "nothing to read" forever. The
status update written every 200 ms eventually fails only after the kernel's TCP retransmission limit
(about 15 minutes on Linux defaults). During that time every subscriber is stale and no event fires.
- Must guarantee: no server message (data or keepalive) within a bound means reconnect.

**D18. Rules are never checked against the live schema.** READ-ONLY. A rule names tables and columns
as compile-time strings (`InvalidationEmitter.java:250-265`). After `ALTER TABLE ... RENAME COLUMN`,
`valuesOf` returns an empty set and nobody is woken; no start-up check exists. (A renamed lookup table
is D10.)
- Must guarantee: at start-up and on every Relation message, each rule's tables and columns are
  resolved; a mismatch degrades to waking every subscriber of the query and raises an event.

**D19. The permanent slot buys nothing and leaks.** READ-ONLY. `Wal.java:49-54`,
`Invalidator.java:55-62`. The slot is permanent, yet the constructor always drops and recreates it, so
nothing survives a restart; subscriptions are in memory anyway. Its only use is resume across a
reconnect. In exchange, a crashed process leaves a slot that retains WAL without limit unless
`max_slot_wal_keep_size` is set, and `Wal.recreate` needs rights to `CREATE PUBLICATION FOR ALL TABLES`
(superuser) on every start.
- Must guarantee: decide deliberately. A temporary slot created on the replication connection plus
  "every reconnect wakes everyone" removes D12 and the leak class; a permanent slot needs ownership and
  an explicit clean-up contract.

### Low

**D20. The collab example cannot start.** `examples/collab/.../CollabApp.java:51-53` builds the
listener without an authorizer; `LiveQueryWsListener.java:176-179` throws.
REPRODUCED: `WsStaleReproTest.theExampleWiringBuilds` → `IllegalState an Authorizer is required`.
There are no tests under `examples/collab`. The one end-to-end reference for the feature has not run
since the authorizer became mandatory.

**D21. A clean checkout tests the processor from Maven Central, not the one in the tree.**
`monolith-runtime/pom.xml:34-45` resolves `monolith-codegen:${project.version}`; the version is still
the released `0.2.0`. OBSERVED: `mvn -pl monolith-reactive -am test` in a fresh worktree downloaded
`monolith-codegen-0.2.0.jar` from Central and failed with
`WidgetsByRegionInvalidation.java:[23,42] incompatible types: java.lang.String is not a functional interface`.
The released processor generates `id -> "SELECT b.region FROM boxes b WHERE b.id = '" + id + "'"`,
that is, row values interpolated into SQL: the published 0.2.0 artifact has SQL injection from table
data in its back-reference lookups.

**D22. An underivable rule is only a compiler NOTE.** `PgTypeProcessor.java:197-200`. Maven hides
notes. A `@PgQuery` with no rule can still be registered with the WebSocket listener by name; it will
push the initial result and never update. Also: `Invalidator.java:220-224` and `WalStream.java:36`
append `key=value` text to the conninfo, which breaks URI-form connection strings.

---

## Worth keeping

1. **Re-execute, do not maintain.** Push the full fresh result per affected subscription. It makes
   at-least-once delivery and "wake everyone" both safe, which is what every recovery path relies on.
2. **A rule per query, derived at build time, value-precise.** The idea is right; the regex derivation
   is not (D2). Keep the interface shape (`PgInvalidationRule`: changed table + column values → params).
3. **Refuse what cannot be derived.** The self-join rejection (`InvalidationEmitter.java:124-136`) is
   the correct instinct. Make it the rule for every unsupported shape.
4. **pgoutput, not test_decoding;** WAL values bound as parameters, never interpolated
   (`PgInvalidate.java:19-21`).
5. **Subscribe before the first query, and run each query inside the per-session send lock**
   (`LiveQueryWsListener.java:103-105,120-122`). Results reach a client in snapshot order and no change
   falls between subscribe and first result. Keep the ordering; move it off the WAL thread.
6. **Apply, then confirm** (`Invalidator.java:76-77`), resume from the slot's confirmed LSN, and
   **gap ⇒ wake everyone** after the new slot exists (`Invalidator.java:106-108`).
7. **One thread owns the replication connection;** `close()` stops it before dropping; slot and
   publication have separate retry budgets; a failed `START_REPLICATION` releases its walsender
   (`WalStream.java:36-45`).
8. **Fail-closed authorizer builder**, identical rejection for unknown and unauthorized, param length
   cap (`LiveQueryWsListener.java:97-101,175-179`).
9. **Slot name validated at one boundary** (`Wal.java:28-42`).
10. **Stream lifecycle events with a `gap` flag** (`ReactiveEvent`), and status updates flushed fully
    (`Pg.java:501-520`).

One design direction the findings point to: D1, D6, D10 and the lookup cost all come from resolving
params by reading the database after the fact. Requiring FULL identity and resolving on a privileged
connection is the minimum; waking at table granularity whenever precision cannot be proven is the safe
default.

---

## Test cases to carry over

Keep the scenario; most need a stronger assertion (see next section).

- `PgOutputTest`: `aRelationCachesTheTableThenAnInsertMapsItsColumns`,
  `anUpdateWithAFullOldTupleCarriesBothOldAndNew`, `anUpdateWithAKeyOldTupleIsAccepted`,
  `anUpdateWithoutAnOldTupleHasOnlyTheNewValues`, `aDeleteCarriesTheOldRow`,
  `nullAndUnchangedColumnsAreOmittedWhileBinaryValuesAreKept`. Byte-level fixtures are good. The last
  three pin down today's behaviour that D1 says is wrong; carry the fixtures, change the expected result.
- `WalTest.validatorGuardsTheBoundary`, `publicOperationsValidateBeforeAnyNativeCall`.
- `RuntimeIT.invalidationResolveBindsKeysSafely` (hostile key is data, not SQL).
- `PgTypeProcessorTest`: `aSelfJoinIsRejectedRatherThanSilentlyCollapsed`,
  `aJoinedParamWalksTheBackReference`, `aMultiHopJoinChainsTheBackReference`,
  `aJoinWrittenChildKeyFirstResolvesTheEdge`.
- `ReactiveHubTest`: `wakesTheMatchingParamAndLeavesOthersAlone`, `unsubscribeStopsDelivery`,
  `aThrowingSubscriberIsIsolatedFromTheOthers` (keep the isolation, drop the swallowing).
- `LiveQueryWsListenerTest`: `anUnauthorizedSubscriptionIsRejectedIdenticallyToAnUnknownQuery`,
  `buildWithoutAnAuthorizerFailsClosed`, `aParamLongerThanTheCapIsRejected`,
  `closingUnsubscribesSoNoFurtherPushesArrive`, `onErrorUnsubscribesTheSession`.
- `ReactiveFaultIT`: all three fault scripts (kill the walsender; kill and drop the slot in a loop;
  close during a reconnect storm). `closeDuringAReconnectStormLeavesNoLeak` already asserts the right
  thing (slot and publication gone).
- `ReactiveChaosIT`: the fixed-seed storm and the scaling timeout.
- `WalHealthIT.dropInactiveReclaimsAnOrphan`, `reportsAnAbsentSlot`.
- New, from this review: all of `StaleReproTest`, the nine counted cases of
  `InvalidationParseReproTest`, and `WsStaleReproTest`. They are written as the property to hold, so
  they turn green when the rebuilt design is right.

---

## Tests that prove little

- **No test sends a generated rule through the WAL.** `InvalidatorIT`, `ReactiveFaultIT` and
  `ReactiveChaosIT` use a hand-written rule that returns `Set.of("all")` for any change on one table.
  `RuntimeIT.invalidationRulesResolveParams` calls the generated rules with hand-built `WalChange`
  maps. The join between "what Postgres actually sends" and "what the rule reads" is never exercised,
  which is why D1, D4, D7 and D8 all pass the suite.
- **Every reactive integration test does INSERT only, on a table set to REPLICA IDENTITY FULL.**
  No UPDATE, DELETE, TRUNCATE, multi-row transaction, joined table, or default-identity table reaches
  the stream in any test.
- **`ReactiveChaosIT.theFeedAlwaysRecovers`** asserts that one change made after the storm arrives and
  that at least one reconnect happened. The writer's inserts during the storm are never counted and
  their failures are ignored. Its own Javadoc says the invariant is "the feed never permanently dies".
  It would pass if every change made during the storm were lost.
- **`ReactiveFaultIT.recoversFromACleanDrop`** asserts `fires >= before + 1` after one insert and a
  `gap=false` event. It does not assert that a change committed while the stream was down is replayed
  exactly because of the slot; a counter increment from any source satisfies it.
- **`ReactiveFaultIT.recoversFromALostSlot`**: the final `fires >= before + 1` can be satisfied by a
  late `invalidateAll` instead of the inserted row. I checked this with a mutant (removed
  `if (gap) hub.invalidateAll()`): this test and the chaos test then fail, so they do detect a missing
  lost-slot re-query. They detect it by timing (the insert lands before the slot is recreated), not by
  design.
- **All of them count listener calls.** None re-runs a query and compares the result with the table.
  "The listener was called" is not "the subscriber is not stale" (D3, D5).
- **`ReactiveHubTest.aThrowingSubscriberIsIsolatedFromTheOthers`,
  `invalidateAllWakesEverySubscriberAndSwallowsAFailingOne`,
  `LiveQueryWsListenerTest.aFailingSendDuringPushIsSwallowed`** assert the swallowing that causes D3.
- **`PgOutputTest.framingMessagesDecodeToNull`** asserts that Truncate decodes to nothing (D7).
  **`aRowMessageBeforeItsRelationIsIgnored`** asserts a silent drop.
- **`PgTypeProcessorTest`** rule tests assert substrings (`contains("JOIN")`,
  `contains("PgInvalidate.resolve")`), not that the rule covers the query's tables.
  `aTableThatCannotReachTheParamIsSkippedFromTheRule` asserts a silently partial rule as correct.
  `aBaseTableFollowedByBareAsKeyword` asserts that invalid SQL (`FROM widgets AS WHERE`) yields a rule.
- **`SlotMonitorIT.emitsSlotHealthThroughTheSeam`** asserts one event on the happy path.
  **`ReactiveEventTest`, `WalChangeTest`, `SlotHealthTest`** test record accessors.
- **`LiveQueryWsListenerTest`** runs against a `FakeSession` whose `send` never blocks and a runner
  that never fails; there is no test with a real Helidon server and socket.

**What "100% line and branch coverage" does not prove here.**
- The gate excludes `Pg`, `WalStream`, `Invalidator` and `SlotMonitor` (`pom.xml:196-205`): the four
  classes that carry the delivery guarantee are not measured.
- The covered classes are covered by tests that assert the defective behaviour (swallowed failures,
  ignored Truncate, partial rules).
- Coverage counts lines executed. Every defect above is a missing behaviour, an unhandled input, or an
  interleaving; none is an unexecuted line.
