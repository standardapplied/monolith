# Monolith 0.2.0 review: summary

2026-11-22. Five independent reviewers examined `main` at `d111e6a`, each with its own PostgreSQL 18
and its own copy of the code. Most findings were reproduced by a test or a SQL script; the reports
mark the few that rest on reading alone. The repro files are under `repros/`.

Ground truth before the review: the full CI build passes here on JDK 25.0.3 against PostgreSQL 18.7,
308 tests in 32 seconds, none skipped.

## Totals

| Report | Defects | Critical | High | Medium | Low |
|---|---|---|---|---|---|
| `runtime.md` | 31 | 6 | 10 | 11 | 4 |
| `queue.md` | 25 | 5 | 8 | 8 | 4 |
| `reactive.md` | 22 | 5 | 7 | 7 | 3 |
| `codegen.md` | 19 | 5 | 7 | 5 | 2 |
| `security.md` | 22 | 0 | 6 | 9 | 7 |
| **Total** | **119** | **21** | **38** | **40** | **20** |

Some findings overlap between reports (the regex SQL reader appears in both `codegen.md` and
`reactive.md`), so the number of distinct defects is somewhat lower.

## Verdict

0.2.0 is a prototype. Its ideas are worth keeping; its code and its tests are not a base to build
on. Every headline guarantee was broken by a reproduced test:

- a transaction reports success after PostgreSQL rolled it back;
- a queue message is settled by a worker that no longer owns it, and "exactly-once" produces two
  effects;
- a live-query subscriber is left with stale data, silently;
- a NULL in an unmarked column corrupts the row that is read back;
- another tenant's row is returned to an application role through one injected expression.

## Why the tests did not catch this

- **Coverage excluded the risky classes.** `Pg`, `Worker`, `WalStream`, `Invalidator` and
  `SlotMonitor` are left out of the coverage gate, so "100%" never included them.
- **Tests ran lines, not guarantees.** All 41 queue tests still pass with the heartbeat, `SKIP
  LOCKED` and the replay guards removed. The live-query chaos test passes if every change made
  during the storm is lost.
- **Generated output was never executed.** No test compiles the generated Java in the codegen
  module, type-checks the generated TypeScript, or runs the generated DDL.
- **Docs claimed what the code does not do.** The security review lists 14 such claims.

## Urgent, outside the rebuild

- **The published 0.2.0 jar has an injection.** The processor on Maven Central concatenates WAL row
  values into generated SQL. `main` has the fix but was never re-versioned, so a clean checkout that
  builds one module resolves the vulnerable jar.
- **The example app cannot start** (it builds the WebSocket listener without an authorizer).

## Requirements for the rebuild, drawn from the findings

Transport and connections
1. Every parameter carries its type; a Java-to-Postgres type mismatch is an error, never a
   reinterpretation.
2. A result is reconciled with its record (column count, types, nullability) before any row is read.
3. A commit is success only if the server's command tag says `COMMIT`.
4. Nested transactions are refused or mapped to savepoints, by design.
5. A pool never loses a slot, and never hands one connection to two callers.
6. Cached statements are invalidated on schema change and are never keyed by a native address.
7. No control loop may hold a carrier thread while idle.

Queue
8. Every settle is fenced by the attempt it belongs to.
9. A claim checks the attempt budget; a crash, an `Error` or an unstorable error message all end in
   the dead-letter state.
10. A worker loop survives a pool timeout and a lost listener; a failed heartbeat is retried.
11. An empty claim is cheap at a million rows in every table state.
12. Transactional acknowledgement holds ownership for the whole handler transaction.

Live queries
13. Invalidation rules come from PostgreSQL's own analysis of the query, never from regular
    expressions; a query whose rule cannot be derived is a compile error.
14. The replica identity each rule needs is checked at start-up.
15. Parameters are compared as typed values, not strings.
16. A failed re-query is retried or reported to the client; it is never acknowledged silently.
17. A re-query never reads a snapshot older than the change that caused it.
18. One slow or failing subscriber cannot stall the others or the slot.

Codegen
19. The binary layout carries a version, and a reader rejects a layout it was not built for.
20. Generated tables have a primary key; identifiers are quoted; DDL is produced as migrations.
21. Generated code is compiled and run in the processor's own tests.

Security
22. Tenant and actor cannot be set by the role that runs application queries.
23. An absent tenant fails closed on every connection, new or reused.
24. Deny wins in every command; users and roles are separate namespaces; grant tables are protected.
25. The audit trail cannot be erased by the owner or by `TRUNCATE`, and stores no plaintext of
    encrypted columns.
26. The WAL reader runs with the least privilege that works, on credentials the query pool never
    sees.
27. Error text returned to callers or stored in tables never contains row values.

## What to keep

- The record-plus-SQL declaration, and compile errors for unsupported types.
- The fixed-area-plus-tail row layout (round trips were correct for every supported type).
- The pool's session reset (tenant setting, role, temp tables and locks were all cleared).
- Envelope encryption that fails closed with no key, and the hardened audit trigger.
- The restrictive tenant policy (cross-tenant writes were blocked).
- For live queries: re-execute, subscribe before the first query, apply then confirm, wake everyone
  after a gap.
- For the queue: enqueue in the caller's transaction, attempts counted at claim, one clock.
