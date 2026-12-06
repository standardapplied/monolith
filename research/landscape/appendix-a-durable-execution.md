# Durable-execution landscape (as of 2026-11-21)

Clones are under `/tmp/claude-1000/-home-dev-workspace/4aeae526-3b99-4092-be1e-8a91ce730241/scratchpad/research-durable/`. Commits read:
- `dbos-inc_dbos-transact-java` @ 928d117 ("dbos-java")
- `dbos-inc_dbos-docs` @ 182933f ("dbos-docs")
- `temporalio_sdk-java` @ f5c8e4e ("temporal-java")
- `restatedev_sdk-java` @ 39c4ffa ("restate-java")

No single docs sample has two steps plus a sleep; each sample below joins verbatim doc lines, with sources named.

## 1. DBOS (Java SDK exists: `dev.dbos:transact` 1.3.0)

- **Execution model:** checkpointed step results. Recovery re-runs the workflow function from its saved inputs; each step returns its checkpoint if one exists. The workflow body must be deterministic (same steps, same order); threading, time and randomness belong inside steps. Inputs and outputs must be serializable; the default serializer is Jackson (`java_jackson`). (dbos-docs `docs/architecture.md`, `docs/java/tutorials/workflow-tutorial.md`; dbos-java `transact/.../json/DBOSJavaSerializer.java:18`)
- **Storage:** all in a Postgres "system database", schema `dbos`.
  - Main tables: `workflow_status`, `workflow_input`, `workflow_output`, `operation_outputs`, `notifications`, `workflow_events`, `streams`, `queues`, `application_versions`.
  - A step row holds workflow id, monotonically increasing `function_id`, name, serialized output or error, child workflow id, and start/complete timestamps.
  - Cost is one write per step plus two per workflow; row size equals your payload size, and the docs say to keep large objects out.
  - Retention policies (time or row thresholds) are a Conductor feature; the library has `deleteWorkflow`. (dbos-docs `docs/explanations/system-tables.md`, `docs/architecture.md`, `docs/conductor/retention.md`, `docs/java/reference/methods.md:684`)
- **Deploys:** two strategies.
  - Patching: `dbos.patch("name")` inserts a marker row in `operation_outputs`; a mistake throws `DBOSUnexpectedStepError`.
  - Versioning: each workflow is tagged with an application version and recovered only by processes on that version, so old processes must drain (blue-green). The fallback version hash covers workflow method bytecode but not the steps they call. (dbos-docs `docs/java/tutorials/upgrading-workflows.md`)
- **Exactly-once:** steps are "tried at least once but never re-executed after they complete"; the docs say steps should be idempotent. For a step that writes to Postgres, `JdbcStepFactory.txStep` commits the step output and your writes in one transaction, using a `tx_step_outputs` table in the application database. A workflow ID is the idempotency key for starts. (`docs/java/tutorials/workflow-tutorial.md`, `step-factory-tutorial.md`)
- **Timers and events:**
  - `dbos.sleep` stores the wake-up time. In Java the thread then sleeps (`Thread.sleep`); a suspend backend is hooked in code, but the docs list suspension as Enterprise for Python/TS/Go only. (dbos-java `transact/.../execution/DBOSExecutor.java:1189-1202`, dbos-docs `docs/architecture.md`)
  - `send`/`recv(topic, timeout)` cover signals and human-in-the-loop, with an idempotency key on send; there is also a `dbos.send_message` PL/pgSQL function.
  - `setEvent`, streams and child workflows (recorded as steps) exist. Wake-ups use LISTEN/NOTIFY. (`docs/java/tutorials/workflow-communication.md`; dbos-java `transact/.../migrations/MigrationManager.java:733`)
- **Recovery:**
  - Each workflow carries an `executor_id`. On launch an executor re-enqueues its own `PENDING` workflows; a dead executor needs Conductor (a hosted control plane over websocket) or a manual recover call.
  - There are no leases. An ownership token (`owner_xid`) is checked in the same transaction as every checkpoint, so a zombie stops at its next checkpoint; steps can still run twice.
  - Poison runs: `maxRecoveryAttempts` (default 100) leads to status `MAX_RECOVERY_ATTEMPTS_EXCEEDED`. An uncaught exception ends the workflow as `ERROR` with no recovery. (`docs/production/workflow-recovery.md`, `docs/explanations/concurrent-executions.md`; dbos-java `transact/.../Constants.java:35`)
- **Ergonomics** (`docs/java/tutorials/workflow-tutorial.md`, two sections joined):
```java
@Workflow
public String workflow() {
  dbos.runStep(() -> stepOne(), "stepOne");
  dbos.sleep(sleepTime);
  dbos.runStep(() -> stepTwo(), "stepTwo");
  return "success";
}
// Example proxy = dbos.registerProxy(Example.class, new ExampleImpl(dbos)); dbos.launch();
```
- **Server:** library plus Postgres only; Conductor is optional but "strongly recommended" for distributed recovery. (`docs/architecture.md`)
- **GraalVM:** UNVERIFIED for the library. The repo has no `META-INF/native-image`; it uses `Proxy.newProxyInstance` (`transact/.../internal/DBOSInvocationHandler.java:44`) and Jackson. Only the CLI ships as a native binary (`docs/java/upgrading.md:488`).
- **Virtual threads:** used by default when available, found by reflection, with a fixed-pool fallback (`DBOSExecutor.java:337`). The build targets Java 17.
- **Size and maturity:** MIT; 5 modules; about 38K main and 56K test Java lines. Releases ran from 0.6.0 (2025-10-29) through 1.0.0 (2026-07-01) to 1.3.0 (2026-11-12), so it is about a year old (GitHub releases API).
- **Performance:** "each Postgres vCPU can process about 1,000 workflows or steps per second", 20K/s on one 16-vCPU server (`docs/architecture.md`). The blog reports 1M/s over 50 shards with no-op workflows; the bottleneck past about 200K/s was dequeue lock contention, fixed with advisory locks (https://www.dbos.dev/blog/one-million-workflows).

## 2. Temporal (Java SDK 1.41.1)

- **Execution model:** deterministic replay of workflow code against a server-held event history. Rules: no mutable globals, `Workflow.sleep` not `Thread.sleep`, `Workflow.currentTimeMillis()`, and only `Workflow`/`Async` concurrency (https://docs.temporal.io/develop/java/workflows/basics). A beta bytecode checker exists (temporal-java `temporal-workflowcheck/README.md`).
- **Storage:** in the Temporal Service database (PostgreSQL, MySQL or Cassandra): tasks, mutable execution state, append-only history, visibility (https://docs.temporal.io/temporal-service/persistence). Limits: history errors at 51,200 events or 50 MB, payloads at 2 MB; Continue-As-New is the escape (https://docs.temporal.io/self-hosted-guide/defaults).
- **Deploys:** `Workflow.getVersion(changeId, min, max)` markers, Worker Versioning (pinning to a deployment version), or a new workflow type name. A mismatch gives a nondeterminism error (`NonDeterministicException` in the SDK), and the workflow "will continue to run, but will not complete" (https://docs.temporal.io/develop/java/versioning, https://docs.temporal.io/encyclopedia/detecting-workflow-failures).
- **Exactly-once:** activities are retried by default (1 s initial, ×2, unlimited attempts), so they are at-least-once and the docs point to idempotence guidance (https://docs.temporal.io/encyclopedia/retry-policies). There is no shared-transaction mechanism with your database.
- **Timers and events:** persisted timers; `@SignalMethod`, `@UpdateMethod`, `@QueryMethod` with `Workflow.await(cond)` for human waits; `Workflow.newChildWorkflowStub`.
- **Recovery:** the server re-dispatches after the Workflow Task Timeout (default 10 s) to any worker. A failing workflow task does not fail the workflow; it stays stuck until fixed (same failure-detection page).
- **Ergonomics** (docs lines joined from workflow basics and timers pages):
```java
private final TitleActivities activity = Workflow.newActivityStub(
    TitleActivities.class,
    ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofSeconds(10)).build());
// in the @WorkflowMethod:
boolean isValid = activity.checkTitleValidity(nameWithTitle);
Workflow.sleep(Duration.ofSeconds(5));
```
- **Server:** required (a cluster plus database).
- **GraalVM:** stated supported; descriptors ship, but users must add proxy config for their own interfaces. JDK proxies, gRPC and Protobuf reflection (temporal-java `docs/AOT-native-image.md`).
- **Virtual threads:** opt-in, JDK 21+ (`WorkerOptions.setUsingVirtualThreads`, `WorkerFactoryOptions.setUsingVirtualWorkflowThreads`). Each workflow occupies a thread under a cooperative deterministic runner.
- **Size and maturity:** Apache-2.0 SDK, MIT server; about 148K main Java lines, 20+ modules; baseline Java 8; frequent releases (`CHANGELOG.md`).
- **Performance on Postgres:** UNVERIFIED, none found in primary sources.

## 3. Restate (Java SDK 2.11.0)

- **Execution model:** replay against a per-invocation journal held by the Restate server, which pushes invocations to your service over HTTP/2 (or request/response on Lambda). Non-deterministic work goes in `Restate.run`; `Restate.random()` and `Restate.instantNow()` are provided (https://docs.restate.dev/develop/java/durable-steps, https://docs.restate.dev/guides/request-lifecycle.md).
- **Storage:** not Postgres. A replicated log (Bifrost) is the source of truth, RocksDB is a derived cache, and snapshots go to an object store (https://docs.restate.dev/references/architecture).
- **Deploys:** immutable deployments; invocations are pinned and "start and end on the same version", so old deployments must stay up. Changing a journaled order gives error RT0016. Pause and resume onto a fixed deployment is possible (https://docs.restate.dev/services/versioning).
- **Exactly-once:** results are journaled once. A run block that fails is retried, so side effects are at-least-once; that is my inference, the docs do not use either label (UNVERIFIED wording).
- **Timers and events:** `Restate.sleep` suspends the handler; awakeables and durable promises cover human-in-the-loop; service calls act as children (https://docs.restate.dev/develop/java/durable-timers, https://docs.restate.dev/develop/java/external-events.md).
- **Poison runs:** exponential retry, then by default the invocation is paused, not killed, at max attempts (https://docs.restate.dev/guides/error-handling.md).
- **Ergonomics** (docs lines joined):
```java
String output = Restate.run("db-request", String.class, () -> doDbRequest());
Restate.sleep(Duration.ofSeconds(10));
Restate.run("my-run", myRunRetryPolicy, () -> writeToOtherSystem());
```
- **Server:** required (`restate-server`, BSL 1.1); the SDK is MIT.
- **GraalVM:** UNVERIFIED; nothing in the repo. On JDK 23+ the state machine is a native Rust library called through the Foreign Function & Memory API, which needs `--enable-native-access`; there is also a ByteBuddy proxy module (restate-java `README.md:201`, `bytebuddy-proxy-support/`).
- **Virtual threads:** the default handler executor when available (`sdk-api/.../HandlerRunner.java:407`).
- **Size and maturity:** about 44K main Java/Kotlin lines, 30+ modules, 29 releases since 2023.
- **Performance:** a search summary of the vendor's own blog gives 17,000 requests/s (84,000 actions/s), p90 76 ms, on 3 nodes for Restate 1.2 (https://restate.dev/blog/announcing-restate-1.2). I did not open the post, so treat it as UNVERIFIED.

## 4. Inngest and Hatchet

**Inngest:** steps are memoized by hashed step ID, not by position, and the server re-invokes your function over HTTP once per step. Because lookup is by ID, a deploy needs no version markers: completed steps keep their results, and new or renamed steps simply run, which can repeat a side effect (https://www.inngest.com/docs/learn/how-functions-are-executed, https://www.inngest.com/docs/learn/versioning). Self-hosting is one binary with SQLite or Postgres and optional Redis; the license is SSPL with a future Apache 2.0 grant. A Java SDK is UNVERIFIED.

**Hatchet:** an MIT task queue with Postgres as its only durability layer, load-tested to 10K tasks/s. Durable tasks may only wait or spawn children, and side effects live in child tasks. A waiting task is evicted to free its worker slot, then replayed from its event log. SDKs are Python, TypeScript, Go and Ruby; there is no Java SDK (https://raw.githubusercontent.com/hatchet-dev/hatchet/main/README.md, https://docs.hatchet.run/v1/durable-tasks).

## What a small Postgres-only Java library should copy / should decline

**Copy**
1. DBOS's step-checkpoint table keyed by (run id, step sequence), with one write per step. It is the smallest mechanism that gives resume-from-last-step, and the queue already has the run row.
2. DBOS's transactional step: commit the step record in the caller's transaction. This is the only real exactly-once on offer in any of these systems, and it extends what the library already does for enqueue.
3. An ownership check inside the checkpoint transaction (DBOS's `owner_xid`). The existing lease already supplies the takeover signal that DBOS delegates to Conductor.
4. A recovery-attempt cap ending in a terminal status, reusing the dead-letter path, or Restate's pause-not-kill.
5. Send/receive with a timeout and a send idempotency key for human waits, plus a sleep that releases the worker by re-enqueueing with a delay (Hatchet's eviction) so a week-long wait does not hold a thread.
6. Consider Inngest's named step keys instead of positional ids. They let a deploy add steps without patch markers, at the cost of weaker mismatch detection. For AI agent loops, where step order is model-driven, this fits better than positional replay.

**Decline**
1. Temporal-style full history replay with determinism rules, `getVersion` markers and history caps: it is the largest source of user error and needs tooling (bytecode checker, replay tests).
2. Any separate server or control plane (Temporal, Restate, Conductor).
3. Proxy or annotation interception (`registerProxy`, self-reference for `@Step`): explicit `run(name, lambda)` needs no reflection and keeps native-image trivial.
4. Bytecode-hash application versions: prefer an explicit version string with drain-or-pin, and state plainly that steps are at-least-once.
5. Sharding, debouncing, streams and cross-language serialization: none is needed at 1K steps/s per vCPU.