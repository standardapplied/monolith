# Adversarial review: `monolith-queue`

Reviewed at `d111e6a` (Java 25, PostgreSQL 18.7, libpq 5, 4 cores).
Scope: `monolith-queue/src/main/java/monolith/pg/queue/*`, its tests, `website/src/content/docs/design/queue.md`, `website/src/content/docs/guides/queue.md`.

Evidence labels:

- **REPRODUCED**: a test in the review worktree shows the wrong outcome against a real database. Repro tests pass when the defect is present. The quoted `EVIDENCE` lines are their output.
- **READ-ONLY**: reasoning from the code; not run.

Repro tests (uncommitted, worktree `/tmp/claude-1000/-home-dev-workspace/4aeae526-3b99-4092-be1e-8a91ce730241/scratchpad/rv-queue`, branch `review/queue`):

- `monolith-queue/src/test/java/monolith/pg/queue/ReviewReproIT.java` (19 tests, all green = all defects present)
- `monolith-queue/src/test/java/monolith/pg/queue/ReviewCrashIT.java` (aborts the JVM)

Line numbers are for the files under `monolith-queue/src/main/java/monolith/pg/queue/`.

Defect count: **5 critical, 8 high, 8 medium, 4 low**.

---

## Guarantees: held or broken

| # | Guarantee (design note) | Verdict | Why |
|---|---|---|---|
| 1 | Atomic enqueue (§2.1) | **Held** for the row and the NOTIFY (both transactional). **Broken** for the `Enqueued` event, which fires before commit (M1). |
| 2 | At-least-once; "more than once only across a crash window" (§2.2) | At-least-once **held** as a safety property (no path deletes or terminally marks an undelivered row). The "only across a crash" clause is **false**: duplicates happen with no crash (C2, C5, H1). Liveness is **broken**: a worker can stop delivering forever without any signal (C1, C4). |
| 3 | Per-key ordering, one at a time (§2.3) | **Broken** in four ways: stale settle after lease loss (C2), sub-second lease (H1), replay (H4), out-of-order commit (H5; the note admits reordering but not concurrent execution). Holds only while leases never expire, nobody replays, and same-key producers are serialized. |
| 4 | No loss (§2.4) | **Held** as "no pending row is dropped". Its second half, "delivered until it succeeds or is dead-lettered", is **broken**: a message can loop forever with no dead letter (H2, H3). |
| 5 | Poison-pill protection (§4, §11) | **Broken**. The claim never compares `attempts` with `max_attempts`. Only a handler that returns or throws an `Exception` is ever dead-lettered. A message that crashes the worker, throws an `Error`, or whose settle statement fails is redelivered forever and blocks its key (H2, H3). |
| 6 | Crash recovery by lease (§4) | **Held** for the simple case (`QueueIT.anExpiredLeaseIsReclaimed`). The reclaim is unfenced, so recovery from a worker that is slow rather than dead corrupts state (C2). |
| 7 | Two workers never get the same row (`SKIP LOCKED`, §11) | **Held** for one claim statement. Not tested: all 41 tests pass with `FOR UPDATE SKIP LOCKED` deleted. |
| 8 | Graceful stop (§6) | **Held** on the normal path. **Broken** when the control loop has already died (C4: `close()` returns without draining), when `close()` is called twice (H7: JVM abort), and unbounded when a handler never returns (M5). |
| 9 | Exactly-once for database-side effects with transactional ack (§8, guide) | **Broken**. The claim is a separate committed statement and the ack is unfenced, so two workers can both commit the handler's writes (C3). |
| 10 | Lease heartbeat keeps a slow handler's claim (§12, guide) | **Broken** after the first heartbeat failure: the scheduler cancels the task for good (C5). |
| 11 | Producer idempotency (§7) | **Held** under READ COMMITTED and under REPEATABLE READ (fails with 40001, which `Tx` retries). The dedupe window silently ends at purge (M2). |
| 12 | "Clock skew: none, all time from Postgres `now()`" (§11) | Mostly held. `runAt` is a client-clock `Instant`. `now()` is transaction start, which matters only if `Queue.claim` is called inside a caller transaction (L4). |
| 13 | NOTIFY wakeup with polling backstop (§6) | Wakeup **held** for inserts. No wake when a key's head completes, a retry falls due, or a message is replayed (H8). The listener is never rebuilt (C4). |

---

## Defects

### Critical

#### C1. Idle workers pin every carrier thread; with as many workers as cores, nothing is delivered and all virtual threads in the JVM starve

- **Where:** `Worker.java:79` (control loop is a virtual thread), `Worker.java:139-144` (`Pg.waitReadable` is a native `poll()` downcall), `Worker.java:101-127` (the idle loop never parks in Java).
- **Scenario:** each worker's control loop is a virtual thread that sits in a native `poll()` for up to `pollInterval`, then makes more native libpq calls, and never unmounts. An FFM downcall pins the carrier and the scheduler does not compensate. With N idle workers (one per topic is the normal deployment) and N carriers (= cores), every carrier is held. A NOTIFY wakes the loop, it claims the message (`attempts` is incremented), submits the handler to a virtual-thread executor, and goes back into `poll()`. The handler never gets a carrier.
- **Evidence: REPRODUCED**, `ReviewReproIT.idleWorkersPinEveryCarrier`:
  ```
  EVIDENCE 4 idle workers on 4 cores: an unrelated virtual thread did not start within 3000ms
  EVIDENCE message enqueued to p0 with 4 idle workers: status=pending after 12022ms (poll interval 4000ms)
  ```
  The starvation hits every virtual thread in the process, including request handlers of the host application.
- **Rebuilt design must guarantee:** no queue thread holds a carrier while waiting. Waiting on the listen socket and all blocking libpq calls of the control loop and heartbeat run on platform threads (or a non-pinning reactor). A test starts `availableProcessors() + 1` idle workers and asserts both delivery latency and the start latency of an unrelated virtual thread.

#### C2. Settle statements are unfenced: a worker that lost its lease still settles (known; confirmed)

- **Where:** `Queue.java:87-97` (`WHERE id = $1` only), `Queue.java:99-101` (heartbeat matches id + `pending` only), `Delivery.java:39,48,56`.
- **Scenario:** A claims m1 (key k, attempt 1); its lease expires while the handler runs. B reclaims m1 (attempt 2) and starts its handler. A finishes and marks m1 `succeeded`. m2 (same key) is now claimable and is delivered while B still runs m1. B then fails and `markPending` turns the succeeded m1 back to `pending`: it will run a third time, after m2.
- **Evidence: REPRODUCED**, `ReviewReproIT.staleWorkerSettlesAfterReclaim`:
  ```
  EVIDENCE worker B reclaimed id=1 attempt=2 while worker A still runs it
  EVIDENCE after stale A settles: m1 status=succeeded while B's handler for m1 is still running
  EVIDENCE claim while B still runs m1 returned ids=[2] (m2=2): two messages of key k in flight at once
  EVIDENCE after B's failure settles: m1 status=pending (a succeeded message is pending again, behind m2 which is in flight)
  EVIDENCE events for m1: [Succeeded[topic=t, id=1, attempts=1], Retried[topic=t, id=1, attempt=2, error=B fails]]
  ```
  The same hole lets a stale failure mark a succeeded message `dead` (replay then duplicates the effect).
- **Rebuilt design must guarantee:** every settle and every lease extension carries a fence (attempt number or a per-claim token) and a `status = 'pending'` guard. A settle that matches zero rows is reported to the caller as "lease lost", emits its own event, and never emits `Succeeded`/`Retried`/`DeadLettered`. A terminal state is never left except by an explicit replay.

#### C3. Transactional ack is not exactly-once: two workers both commit the handler's writes

- **Where:** `Worker.java:129-136` (claim is its own autocommit statement), `Delivery.java:32-33` (handler transaction ends with the unfenced `markSucceeded`).
- **What the mode really gives:** the handler's writes and the ack commit together in one transaction. Nothing ties that transaction to the claim. The handler transaction takes no lock on the queue row until its last statement, so a reclaim during the handler is not blocked, and the ack succeeds whatever happened to the row in the meantime.
- **Scenario:** A claims, starts the handler transaction, inserts. The lease expires (C5, H1, a long handler, a stalled process). B claims, inserts, acks, commits. A acks, commits. Two rows.
- **Evidence: REPRODUCED**, `ReviewReproIT.transactionalAckAppliesTheWriteTwice`:
  ```
  EVIDENCE transactional ack: B outcome=SUCCEEDED, status=succeeded, side_effect rows for the one message=2
  ```
- **Other paths in this mode (READ-ONLY):** handler failure rolls back and then records the retry in a separate statement (correct). A worker death between claim and handler is recovered by lease expiry with no effect applied (correct). `Tx.tx` re-runs the handler up to 3 times on 40001/40P01 inside one attempt (fine for database-only handlers; must be documented). A handler that calls `Tx.tx` on the given connection commits the outer transaction early and breaks the atomicity; nothing prevents it.
- **Rebuilt design must guarantee:** in this mode the ack is conditional on still owning the message, checked inside the handler's transaction, and a lost ownership rolls the transaction back. Either the claim row lock is held for the whole handler transaction (claim and handler in one transaction, no lease), or the transaction begins by locking the row with the fence and ends with a fenced ack whose zero-row result aborts the commit. Test: two workers, forced lease expiry, exactly one side-effect row.

#### C4. One transient failure kills the control loop for good, silently

- **Where:** `Worker.java:129-136` (`source.lease().getOrThrow()`, `Queue.claim(...).getOrThrow()`), `Worker.java:139-144` (`Pg.drainNotifications` throws on a broken listener), `Worker.java:101-127` (no catch, no restart).
- **Scenario 1:** the pool is busy for longer than its lease timeout once (10 s default, shared with the application). `claimBatch` throws, the control virtual thread ends, `running` stays `true`. The worker never claims again. The only trace is a stack trace on stderr.
- **Scenario 2:** the LISTEN connection drops (failover, idle timeout at a proxy, `pg_terminate_backend`). Same outcome. The listener is never reopened.
- **Evidence: REPRODUCED**, `ReviewReproIT.controlLoopDiesOnOnePoolTimeout` and `ReviewReproIT.listenerLossKillsTheWorker`:
  ```
  Exception in thread "monolith-queue-t" java.lang.RuntimeException: pool exhausted, no connection available within PT0.2S
  EVIDENCE pool was busy for 700ms (lease timeout 200ms); 3s after it freed: status=pending attempts=0
  Exception in thread "monolith-queue-t" java.lang.RuntimeException: java.lang.RuntimeException: PQconsumeInput failed
  EVIDENCE terminated 1 LISTEN backend; 3s after an enqueue: status=pending attempts=0
  ```
  After the loop dies, `handlers.close()` (line 126) is never reached, so `close()` returns without waiting for in-flight handlers.
- **Rebuilt design must guarantee:** no failure of a claim, a pool lease, or the listener ends the worker. Each is retried with backoff and reported through an event; the listener is rebuilt, and polling continues while it is down. The worker exposes its health. Tests: kill the listener backend, exhaust the pool, restart the database; delivery resumes each time.

#### C5. The heartbeat stops forever after its first failure

- **Where:** `Worker.java:78` (`scheduleAtFixedRate`), `Worker.java:180-191` (`getOrThrow` twice). A periodic task that throws is cancelled by the executor; nothing observes the exception.
- **Scenario:** pool sized to `concurrency` (the guide says "plus a small margin"); all connections are held by handlers for longer than the pool timeout at one heartbeat tick. From then on no lease of this worker is ever renewed. Every handler that runs longer than `lease` is reclaimed by another worker while still running, which leads straight into C2 and C3.
- **Evidence: REPRODUCED**, `ReviewReproIT.heartbeatDiesSilentlyAfterOneFailure`:
  ```
  EVIDENCE 3s into m2's handler (lease 2s, heartbeat every 666ms): lease expired=t, a second claimer got ids=[2] attempt=2
  ```
- **Rebuilt design must guarantee:** a heartbeat failure is retried and reported, never fatal to the heartbeat. A handler whose lease could not be renewed is told so (cancellation signal), and its settle is rejected by the fence. The heartbeat does not compete with handlers for pool connections.

### High

#### H1. A lease under one second becomes zero; fractional seconds are dropped

- **Where:** `Queue.java:173` and `Queue.java:206` (`(double) lease.toSeconds()` truncates), no validation in `Worker.Builder`.
- **Scenario:** `withLease(Duration.ofMillis(900))` writes `lease_until = now() + 0 s`. The message is claimable again by the very next statement, including the same worker's next loop turn.
- **Evidence: REPRODUCED**, `ReviewReproIT.subSecondLeaseDeliversTheSameMessageConcurrently`:
  ```
  EVIDENCE lease=900ms, one message: handler invocations=4, max concurrent=4, attempts=4
  ```
  A lease of 1.9 s is silently 1 s.
- **Rebuilt design must guarantee:** durations reach SQL without loss (bind an interval or milliseconds), and the builder rejects a lease below a stated minimum, at construction.

#### H2. A message whose worker crashes is redelivered forever; `max_attempts` is not enforced at claim

- **Where:** `Queue.java:70-85` (no `attempts < max_attempts` condition, no dead-lettering of expired rows that have spent their budget).
- **Scenario:** a payload that kills the JVM (out of memory, native crash) is reclaimed after each lease expiry, attempt 3 of 2, 4 of 2, and so on. It never dead-letters and its key stays blocked. This is the exact case the design note uses to justify counting at claim time (§4, §11).
- **Evidence: REPRODUCED**, `ReviewReproIT.aCrashingMessageExceedsItsAttemptBudget`:
  ```
  EVIDENCE maxAttempts=2, worker crashes on every claim: 4th claim delivered attempt=4, status=pending, successor 2 status=pending attempts=0
  ```
- **Rebuilt design must guarantee:** a row whose lease has expired with its budget spent is moved to `dead` (with a reason such as "lease expired on final attempt") instead of being delivered again. A handler never sees `attempt > maxAttempts`.

#### H3. Handler `Error`s and failed settle statements are swallowed; the message loops with no record

- **Where:** `Delivery.java:74` (catches `Exception` only), `Delivery.java:39,48,56` (`getOrThrow` on settle), `Worker.java:116-123` (the `Future` is never inspected).
- **Scenario 1:** the handler throws an `Error` (`AssertionError`, `StackOverflowError`, `NoClassDefFoundError`). Nothing is written: no `last_error`, no event, no log. The message comes back after each lease expiry, forever (with H2).
- **Scenario 2:** the settle statement itself fails. A failure text containing a NUL character is rejected by Postgres, for `markPending` and for `markDead` alike, so the message can never be retried-with-record or dead-lettered.
- **Evidence: REPRODUCED**, `ReviewReproIT.anErrorFromTheHandlerNeverDeadLetters` and `ReviewReproIT.aNulInTheErrorLoopsForever`:
  ```
  EVIDENCE handler throws an Error, maxAttempts=2: after 6.5s invocations=7, row=pending attempts=7 last_error=NULL
  EVIDENCE failure text with a NUL, maxAttempts=1: java.lang.RuntimeException: execParams failed (7): ERROR:  invalid byte sequence for encoding "UTF8": 0x00 ; status=pending
  ```
- **Rebuilt design must guarantee:** every way a handler can end (success, failure result, any `Throwable`) reaches a settle. Error text is sanitised and bounded before it is stored. A settle that fails is retried and then reported through an event; it is never dropped.

#### H4. Replay puts a message back in front of, and beside, later messages of its key

- **Where:** `Queue.java:107-111`.
- **Scenario:** m1 dead-letters, which unblocks the key by design; m2 is in flight. `replay(m1)` makes m1 pending with its old id. The `NOT EXISTS` test only looks at earlier ids, so m1 is claimable at once while m2 runs. Later messages (m2, m3) may already have succeeded, so m1's effect lands on top of newer state.
- **Evidence: REPRODUCED**, `ReviewReproIT.replayRunsBesideALaterMessageOfTheKey`:
  ```
  EVIDENCE m1 dead, m2 in flight (id 2), replay(m1): next claim returned ids=[1] (m1=1, m2=2, m3=3)
  EVIDENCE replay of a missing id returns Success[value=null]
  ```
- **Rebuilt design must guarantee:** the spec states where a replayed message sits in its key's order and enforces one-at-a-time for it (for example: replay waits for the key to have nothing in flight, or re-enters at the tail under a new sequence). Replay reports whether it changed a row.

#### H5. Same-key enqueues that commit out of id order run concurrently, not merely reordered

- **Where:** `Queue.java:75-78` (head-of-key decided by id against the statement snapshot).
- **Scenario:** T1 gets id 1 and stays open. T2 gets id 2 and commits. A worker claims id 2 (no earlier pending row is visible). T1 commits. Id 1 is now the head and is claimed while id 2 is still in flight.
- **Evidence: REPRODUCED**, `ReviewReproIT.outOfOrderCommitRunsTheKeyConcurrently`:
  ```
  EVIDENCE id 1 committed after id 2: claimed 2 first, then [1] while it was still in flight
  ```
  The design note (§2.3 caveat) concedes the reorder. It does not concede the loss of "one at a time", which holds for no producer that fails to serialize on the key.
- **Rebuilt design must guarantee:** one-at-a-time per key holds whatever the producers do (a key with a message in flight yields nothing else). Order under unserialized producers is then a documented weaker property, or the enqueue serializes on the key itself.

#### H6. An empty claim costs O(pending rows of the topic); blocked keys and scheduled rows turn every poll into a full scan

- **Where:** `Queue.java:47-48` (index `(topic, msg_key, id)` cannot serve `ORDER BY id`, holds neither `run_at` nor `lease_until`), `Queue.java:70-85`.
- **Evidence: REPRODUCED**, see "Claim query measurements": 1.5 s per empty claim with one blocked key of 1M rows, 8.6 s with 1,000 blocked keys, 130 ms with 1M scheduled rows. Each worker runs this at every poll interval (1 s default) and on every NOTIFY.
- **Rebuilt design must guarantee:** claim cost is bounded by the batch size and independent of the number of blocked, scheduled, leased and terminal rows. The spec carries an acceptance test on a 1M-row table in these states with a buffer budget.

#### H7. `close()` twice aborts the JVM; an interrupted `close()` frees a connection still in use

- **Where:** `Worker.java:194-214`.
- **Scenario 1:** second `close()` calls `Pg.finish(listenConn)` again (double free). On the pooled-listener path it releases the same connection to the pool twice, so two leasers share one `PGconn`.
- **Scenario 2 (READ-ONLY):** if the closing thread is interrupted, `control.join()` throws, and `close()` goes on to `Pg.finish(listenConn)` while the control loop may still be inside `poll()`/`PQconsumeInput` on it.
- **Evidence: REPRODUCED** (scenario 1), `ReviewCrashIT.closingTwice`:
  ```
  EVIDENCE first close returned
  free(): double free detected in tcache 2
  [ERROR] Process Exit Code: 134
  ```
- **Rebuilt design must guarantee:** `close()` is idempotent and never releases a native resource while another thread can touch it.

#### H8. A keyed backlog drains at about one message per poll interval

- **Where:** `Worker.java:108-112`. After submitting a handler the loop claims again at once, finds the successor still blocked, and sleeps for `pollInterval`. Nothing wakes it when the handler finishes; NOTIFY fires on insert only. The same applies to retries falling due and to replays.
- **Evidence: REPRODUCED**, `ReviewReproIT.aKeyDrainsOneMessagePerPollInterval`:
  ```
  EVIDENCE 6 same-key messages, no-op handler, default 1s poll: drained in 4042ms
  ```
- **Rebuilt design must guarantee:** completing a message makes the worker claim again immediately; the wait is bounded by the next known due time (`min(run_at)`), not only by a fixed interval.

### Medium

#### M1. Events do not follow the facts

- **Where:** `Queue.java:155-157`, `Delivery.java:35-61`.
- `Enqueued` fires when the INSERT returns, before commit. **REPRODUCED**, `ReviewReproIT.enqueuedEventIsEmittedForARolledBackEnqueue`: `rolled-back enqueue: rows=0, Enqueued events=1`.
- `Succeeded` / `Retried` / `DeadLettered` fire without checking that the UPDATE matched a row in the expected state (see C2 output: `Succeeded` then `Retried` for one id).
- No event on: delivery start (the note's `QueueDelivered`), lease expiry and reclaim, handler `Error`, settle failure, heartbeat failure, control-loop death, replay, purge, deduplicated enqueue.
- **Must guarantee:** an event is emitted only after the fact it names is durable, and every terminal path of a delivery and every worker fault has one.

#### M2. Idempotency key semantics are accidental

- **Where:** `Queue.java:61-68`, `Queue.java:258-265`.
- The key is remembered only while the row exists. After `purgeSucceeded` the same key enqueues again. **REPRODUCED**, `ReviewReproIT.idempotencyKeyIsForgottenByPurge`: `first id=1, second id=2, pending rows=1`.
- The returned id may belong to a succeeded or dead message; a different payload or key under the same idempotency key is accepted silently.
- Concurrent uncommitted insert of the same key: the second enqueue blocks until the first ends, then returns the first id (READ COMMITTED) or fails with 40001 (REPEATABLE READ). **REPRODUCED** as correct, `ReviewReproIT.idempotentEnqueueUnderConcurrencyAndIsolation`:
  ```
  EVIDENCE second enqueue of the same key while the first is uncommitted: finished after 1s=false
  EVIDENCE after the first commits: Success(1) (first id=1, waited 1001ms)
  EVIDENCE REPEATABLE READ, key committed by another session after our snapshot: Failure(... could not serialize access due to concurrent update)
  ```
- **READ-ONLY:** if the conflicting row is purged between the INSERT and the follow-up SELECT, `existingId` reads row 0 of an empty result and throws out of `enqueue` (an exception, not a `Result`), leaking the first result handle (`Pg.clear(res)` at line 154 is skipped).
- **Must guarantee:** a stated dedupe window that does not depend on purge timing; one statement that returns the id (no second read); a defined answer for "same key, different content".

#### M3. The handler can leave the connection in a state that voids the ack

- **Where:** `Delivery.java:39` (ack runs on the handler's connection), `Delivery.java:66` (release rolls back).
- **Evidence: REPRODUCED**, `ReviewReproIT.aHandlerThatLeavesATransactionOpenLosesTheAck`:
  ```
  EVIDENCE handler left a transaction open: outcome=SUCCEEDED, Succeeded events=1, status=pending, side effects=0
  ```
- **Must guarantee:** in separate-ack mode the ack does not depend on the handler's connection state (own connection, or verify the transaction status before settling and treat a dirty connection as a failure).

#### M4. Storage growth and churn

- Every claim, heartbeat and ack is a non-HOT update because `updated_at` is indexed (`Queue.java:51-52`). Measured: 4,000 updates, `n_tup_hot_upd = 0`. Each heartbeat adds an index entry per in-flight row in every index that covers the row.
- Dead rows have no purge at all. Succeeded rows are purged by one unbounded `DELETE ... RETURNING id` that ships every id to the client just to count them (`Queue.java:113-116`, `Queue.java:241`).
- `deadLetters` has a limit but no cursor, so only the oldest N are ever visible.
- **Must guarantee:** bounded-batch purge for both terminal states, a paged dead-letter listing, and lease renewal that does not touch indexed columns.

#### M5. No bound on a handler or on shutdown

- `Worker.java:126` and `Worker.java:204` wait forever. A handler that never returns keeps its lease renewed, blocks its key forever, and makes `close()` hang. There is no handler deadline and no interrupt.
- **READ-ONLY.**
- **Must guarantee:** a handler deadline and a drain deadline, both explicit, with a defined outcome (the message goes back to pending through the fence).

#### M6. An attempt is burned when the handler cannot get a connection

- `Delivery.java:29` throws when the pool lease fails. The claim already counted the attempt; nothing is recorded; the message is invisible until the lease runs out.
- **READ-ONLY.** Same mechanism as C4/C5 (`getOrThrow` on a pool lease).
- **Must guarantee:** a message that was claimed but never handed to the handler is released at once without spending an attempt.

#### M7. The builder validates nothing

- `Worker.java:217-266`. `withConcurrency(0)` spins forever at 5 ms; `withPollInterval(Duration.ZERO)` is a hot claim loop; a `null` lease fails after the listener connection is open (leaked); a failing `LISTEN` also leaks it (`Worker.java:73-76`).
- **READ-ONLY.**
- **Must guarantee:** all arguments checked at build time, and `start()` releases what it opened when it fails.

#### M8. The heartbeat can re-lease a message that was just returned for retry

- `Worker.java:184` snapshots the in-flight ids; `Delivery` commits `markPending` before `inFlight.remove` (`Worker.java:120`). A beat in between sets `lease_until = now() + lease` on a row that is waiting for its backoff, which delays the retry by a full lease. `extendLease` checks only `status = 'pending'`.
- **READ-ONLY.** The fence from C2 removes it.

### Low

- **L1. Design note and guide do not match the code.** `metadata` is never written or read and `DeliveredMessage` has no such field (known); trace-context capture (§10) and the LSN strict-order seam (§12) do not exist; `QueueDelivered` is not emitted; the note names `ackInHandlerTransaction`, `.concurrency()`, `.lease()`, and a one-argument handler, none of which exist.
- **L2. NOTIFY.** One `pg_notify` per row (known): 200,000 rows in one transaction took 1,005 ms with the trigger and 701 ms without (+43%); Postgres collapses them to one notification at commit, so the cost is all producer-side. Every notification wakes every worker of the topic, and each then runs the claim (multiply by H6). `close()` wakes them all again and opens a fresh connection to do so (`Worker.java:151-169`). Behind a transaction pooler the LISTEN is ineffective and only the poll remains; nothing detects or reports that. Channel construction is safe: topic is validated in Java and by a CHECK, 15 + 48 = 63 bytes, a trailing newline is rejected (checked).
- **L3. Silent no-ops.** `replay` of a missing or non-dead id returns success (reproduced above); `purgeSucceeded` truncates `olderThan` to whole seconds.
- **L4. `now()` is transaction start.** `Queue.claim` is public and takes any connection. Inside a caller transaction the lease is counted from the transaction's start and the claimed rows stay locked until commit. In transactional-ack mode `updated_at` of a succeeded row is the handler transaction's start. Enqueue inside a long transaction stamps `run_at` at its start, which is harmless.

### Checked and found sound

- Payload: empty payload round-trips; a 64 MiB payload enqueues in 455 ms and is claimed in 211 ms (`ReviewReproIT.emptyPayloadAndLargePayload`). A batch of large payloads is loaded whole into memory; there is no size cap.
- The claim statement itself: `LIMIT` is applied after `LockRows`, so locked rows do not consume the limit; a row changed between snapshot and lock is rechecked; null keys bypass the sub-select. No starvation or skip found within one topic.
- Purge of succeeded rows does not affect ordering (ordering reads pending rows only).
- No lost wakeup between an empty claim and the wait: the listener is registered before the first claim and the socket stays readable until drained.

---

## Claim query measurements

PostgreSQL 18.7, default settings, table `VACUUM ANALYZE`d, `EXPLAIN (ANALYZE, BUFFERS)` of the exact `CLAIM_SQL` with batch 8, 1,000,000 rows, 1-byte payloads. Timings are from a second and third run on a warm cache. Runs D2 and E overlapped with a mostly idle test JVM on the same 4 cores; buffer counts are unaffected.

| Scenario | Rows claimed | Plan for the `due` scan | Shared buffers touched | Time |
|---|---|---|---|---|
| A. 1M succeeded + 100 pending due, null key | 8 | partial index `monolith_queue_claim`, 100 rows, sort | 131 | 0.27 ms |
| B. 1M pending due, null key | 8 | primary key scan in id order, stops after 8 | 140 | 0.28 ms |
| C. 1M pending due, 10,000 keys x 100, heads free | 8 | primary key scan, 8 sub-select probes | 164 | 0.30 ms |
| D. 1M pending, **one key**, head in flight | 0 | primary key scan of all rows, sub-select run 999,999 times (as a seq scan) | 2,027,424 | **1,440-1,510 ms** |
| D2. 1M pending, 1,000 keys x 1,000, every head in flight | 0 | primary key scan of all rows, 999,000 index probes | 3,015,079 | **8,560-8,610 ms** |
| E. 1M scheduled for tomorrow, null key | 0 | primary key scan of all rows, `run_at` read from the heap | 15,081 | **131-135 ms** |
| F. 900k succeeded + 90k scheduled + 10k pending in 100 keys, heads in backoff | 0 | primary key scan of all 1M rows, including the 900k succeeded | 45,084 | **122-128 ms** |

Reading:

- The happy path (A, B, C) is cheap and flat.
- Any claim that finds fewer rows than its limit scans everything that is pending for the topic. That is the steady state of a healthy queue (workers idle between messages) as soon as there is a backlog of blocked or scheduled rows.
- In F the planner walks the primary key through the succeeded history as well, so the claim also grows with rows that `purgeSucceeded` has not removed. The design note's claim that "the partial index keeps the hot path fast regardless" does not hold.
- D is the per-key design's own worst case: one slow or failing head with a long tail behind it. Each idle poll of each worker costs 1.5 s of CPU, every second.
- The index `(topic, msg_key, id) WHERE status = 'pending'` serves only the sub-select. It cannot return rows in id order for a topic and carries neither `run_at` nor `lease_until`.

---

## Worth keeping

- **Enqueue as one INSERT on the caller's connection**, so atomicity is the database's, with a transactional NOTIFY.
- **One table, `topic` column, terminal rows kept** for audit and replay; three statuses with "in flight = pending + lease". Keep the idea, add the fence.
- **Head-of-key rule**: a key yields only its oldest pending message, and a failing head holds the key. The rule is right; the lookup needs a different shape (H6) and must also hold for in-flight later messages (H4, H5).
- **`FOR UPDATE SKIP LOCKED` batch claim sized to free handler slots**, with no prefetch buffer: nothing is claimed that is not started at once.
- **Attempt counted at claim** (the reasoning in §4 is correct), completed by enforcing the budget at claim (H2).
- **Lease plus heartbeat, no reaper process**, with all time taken from the database.
- **LISTEN before the first claim, drain-then-claim loop, polling as backstop.** The ordering of those steps is correct and has no lost-wakeup window.
- **Dedicated unpooled listener connection** when the source targets one database, so the listener never takes a pool slot.
- **`Delivery` as a sequential, thread-free unit** that can be driven directly in tests. All the deterministic repros above use it.
- **Topic validation in one place plus a CHECK constraint**, with the 48-character cap derived from the 63-byte channel limit.
- **`Result`-returning handler with a thrown exception mapped to failure**; pluggable `Backoff` as a function of the attempt.
- **Both ack modes** as a concept. The transactional mode is the feature that justifies the module; it needs C3 fixed to be true.
- **The honest ordering caveat** in §2.3 as a style of contract writing (state the limit and why), extended to the cases found here.

---

## Test cases to carry over

Existing, worth keeping as they are:

| Test | Asserts |
|---|---|
| `QueueIT.enqueueIsAtomicWithTx` | rollback removes the message, commit keeps it |
| `QueueIT.claimRespectsPerKeyOrdering` | head of each key only, null keys free, all delivered fields |
| `QueueIT.anExpiredLeaseIsReclaimed` | reclaim after expiry counts a second attempt |
| `QueueIT.aClaimedMessageIsLeased` | a leased row is not handed out again |
| `QueueIT.deduplicatesByIdempotencyKey` | second enqueue returns the first id, one row |
| `QueueIT.schemaConstraintsRejectInvalidRows` | database-level rejection of bad topics and budgets |
| `QueueIT.deadLettersAndReplay` | listing fields, replay resets the budget (extend with H4) |
| `DeliveryIT.transactionalAckRollsBackOnFailure` | handler writes roll back, message retried |
| `DeliveryIT.aThrownExceptionIsAFailure` | exception becomes a recorded failure |
| `WorkerIT.notifyWakesASlowlyPollingWorker` | delivery well inside a 30 s poll interval; fails if the trigger is removed |
| `WorkerIT.closeWaitsForInFlight` | drain on close |
| `WorkerIT.deliversWithASingleConnectionPool`, `closeDoesNotBlockOnAnExhaustedPool` | listener does not take a pool slot |
| `BackoffTest`, `MessageTest` | value-level rules |

New, from this review (each is a repro today and becomes a regression test once inverted):

| Repro in `ReviewReproIT` | Property to assert in the rebuild |
|---|---|
| `staleWorkerSettlesAfterReclaim` | a settle after lease loss changes nothing and reports "lease lost"; the key never has two messages in flight |
| `transactionalAckAppliesTheWriteTwice` | exactly one side-effect row under forced lease expiry |
| `idleWorkersPinEveryCarrier` | cores + 1 idle workers: delivery and unrelated virtual threads are not delayed |
| `controlLoopDiesOnOnePoolTimeout`, `listenerLossKillsTheWorker` | delivery resumes after pool exhaustion and after the listener backend is terminated |
| `heartbeatDiesSilentlyAfterOneFailure` | leases keep being renewed after a failed beat |
| `subSecondLeaseDeliversTheSameMessageConcurrently` | sub-second lease is rejected or honoured exactly |
| `aCrashingMessageExceedsItsAttemptBudget` | budget spent + lease expired = dead, successor unblocked |
| `anErrorFromTheHandlerNeverDeadLetters`, `aNulInTheErrorLoopsForever` | any `Throwable` and any error text end in a recorded retry or dead letter |
| `replayRunsBesideALaterMessageOfTheKey` | replay never runs beside another message of its key; replay of a non-dead id is reported |
| `outOfOrderCommitRunsTheKeyConcurrently` | one at a time per key under unserialized producers |
| `aKeyDrainsOneMessagePerPollInterval` | N same-key messages drain in handler time, not N poll intervals |
| `enqueuedEventIsEmittedForARolledBackEnqueue` | no `Enqueued` for a rolled-back enqueue |
| `idempotencyKeyIsForgottenByPurge`, `idempotentEnqueueUnderConcurrencyAndIsolation` | the stated dedupe window; blocking and 40001 behaviour pinned |
| `aHandlerThatLeavesATransactionOpenLosesTheAck` | a dirty handler connection is a failure, not a silent lost ack |
| `emptyPayloadAndLargePayload` | payload bounds |
| `ReviewCrashIT.closingTwice` | `close()` is idempotent |

Missing entirely and needed: two concurrent claimers never return the same id (many rounds); a scheduled `runAt` is not delivered early and is delivered on time; backoff delay is actually applied in the database; a claim on a 1M-row table in states D, D2, E, F stays within a buffer budget; delivery across a database restart.

---

## Tests that prove little

Mutation check: with the following five changes applied together, all 41 existing tests pass (run of `QueueIT, WorkerIT, DeliveryIT, BackoffTest, MessageTest`; `WorkerIT` took 33 s instead of 1.5 s and stayed green):

1. the heartbeat is never scheduled (`Worker.java:78` removed);
2. `FOR UPDATE SKIP LOCKED` removed from the claim (`Queue.java:80`);
3. `extendLease` without `AND status = 'pending'` (`Queue.java:101`);
4. `replay` without `AND status = 'dead'` (`Queue.java:111`);
5. `close()` never wakes the listener (`Worker.java:198`).

So nothing tests lease renewal by a worker, claim exclusivity, or the guards on replay and lease extension.

A second mutation set (claim ignores `run_at`; retry delay forced to zero) is caught by exactly one test, `DeliveryIT.emitsObservabilityEvents`, and only by accident: it claims "the next message" and relies on the 1 s backoff to hide the previous one. No test asserts scheduling or backoff on purpose.

Individual tests:

| Test | Would still pass if... |
|---|---|
| `WorkerIT.preservesPerKeyOrder` | ...ordering broke under contention. One worker, one process, no-op handler that finishes before the next claim, no retry, no second worker, no lease expiry. It asserts the order of handler starts, not that executions never overlap. |
| `WorkerIT.transactionalAckCommitsHandlerWrites`, `DeliveryIT.transactionalAckSuccess` | ...the write were applied twice or outside the ack's transaction. They check "one row after one delivery". |
| `WorkerIT.deliversEveryMessage` | ...messages were delivered twice or concurrently; it only counts `succeeded` rows. |
| `WorkerIT.retriesThenSucceeds`, `deadLettersWhenExhausted` | ...backoff were ignored; only the final attempt count is checked. |
| `QueueIT.extendLeasePushesTheLeaseOut` | ...the worker never called it. It calls the package-private method directly. |
| `QueueIT.purgeSucceededDeletesFinished` | ...purge ignored the topic or deleted pending or dead rows; the table holds one succeeded row. |
| `QueueIT.surfaceFailureWhenTableMissing` | proves that a missing table is an error; exists for branch coverage. |
| `DeliveryIT.enumExposesValues` | asserts `values().length == 3`; exists for coverage only. |
| `DeliveryIT.emitsObservabilityEvents` | ...events fired on the wrong path. It checks one event per kind on the happy path, never the absence of an event. |
| `QueueIT.deadLettersAndReplay` | ...replay broke ordering or resurrected a succeeded row; one message, one key. |

What the "100% line and branch" gate does not prove here:

- `Worker` and `Worker.Builder` are **excluded** from the gate (`pom.xml:210-211`). The class that holds the loop, the heartbeat, the listener and shutdown, and with them C1, C4, C5, H7, H8 and M7, is not measured at all.
- The correctness of this module lives in SQL strings and in interleavings between processes. Coverage counts neither. Every statement in `CLAIM_SQL` is "covered" by one execution, whether or not its `WHERE` clause is right; the five surviving mutations above are all in covered or excluded code.
- Covered lines such as `getOrThrow()` hide the untested branch inside the callee (the failure case), which is where C4, C5 and H3 are.
- All integration tests skip themselves when no database is reachable (`assumeTrue`), so a green run does not by itself mean they ran.

---

## Build note

`mvn -pl monolith-queue -am ... test` fails in the worktree at `monolith-runtime` test compilation (`WidgetsByRegionInvalidation.java:[23,42] incompatible types: java.lang.String is not a functional interface`): the annotation processor is taken from a stale `monolith-codegen` in `~/.m2`. Adding `monolith-codegen` to the reactor (`-pl monolith-codegen,monolith-queue -am`) makes it build. Not a queue defect.
