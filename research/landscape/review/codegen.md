# Codegen review: `monolith-api`, `monolith-codegen`, generated output, TypeScript client

Reviewed at `d111e6a`. Scope: `PgTypeProcessor.java`, `InvalidationEmitter.java`, their test, the
output they generate, and `clients/typescript` where it must agree with the Java layout. Runtime
classes (`PgBridge`, `PgCodec`, `PgOutput`) are cited only where the generated code depends on them.

**How things were verified.** "REPRODUCED" means I ran the real processor (javac, `-proc:full`, with
`monolith-runtime` on the classpath so the generated code is actually compiled), and where stated ran
the generated code against Postgres 18 or ran the generated TypeScript in Node 22. All fixtures are in
the worktree, uncommitted:

- `/tmp/claude-1000/-home-dev-workspace/4aeae526-3b99-4092-be1e-8a91ce730241/scratchpad/rv-codegen/review-probes/`
  - `run.sh <case>` runs the processor over `<case>/src`; output lands in `<case>/out/{gen,sql,ts,lock,javac.log}`
  - `q_*` = one `@PgQuery` SQL shape each; `t_*` = naming/type/DDL cases; `rt/` = round-trip and database probe (`rv.Main`); `evo1..3` + `ts/probe.ts` = layout evolution and TypeScript probes; `inc/` = incremental compile

"READ-ONLY" means reasoning from the code without a run.

**Count: 19 defects** — 5 critical, 7 high, 5 medium, 2 low.

---

## Defects

### Critical

#### C1. A NULL in a column not marked `@PgNull` silently corrupts the row

- Where: `monolith-runtime/.../PgBridge.java:43` (sets a bitmap bit unconditionally); `PgTypeProcessor.java:140` (bitmap exists only if some component is `@PgNull`); `PgTypeProcessor.java:394-398` (only `@PgNull` accessors check the bit).
- Scenario A (no bitmap): the collab example without its `coalesce` —
  `@PgQuery("SELECT id, title, done, assignee FROM rv_tasks WHERE board_id = $1 ...") record NoNullMark(UUID id, String title, boolean done, String assignee)`, row with `assignee IS NULL`.
  The record has no bitmap, so byte 0 is the first byte of `id`. The bridge still does `buf[3 >> 3] |= 1 << 3`.
  Result: `id()` returns `08112233-…` for a row whose id is `00112233-…`; `assignee()` returns `""`. No exception.
- Scenario B (bitmap present, other column unmarked): `record PartNull(UUID id, @PgNull String note, int qty)` with `qty IS NULL` → `qty()` returns `0`.
- Scenario C: `record UuidAsText(String id, String qty)` with a NULL second column → the bit lands in the first var-length header, the offset becomes `33554448`, accessor throws `IndexOutOfBoundsException` later, far from the cause.
- Evidence: REPRODUCED (`rt/src/rv/Main.java`, lines "NoNullMark", "PartNull", "uuid,int4 read as String,String").
- Required property: a NULL arriving for a non-nullable component fails the query call with an error naming the query, row and column. A null indicator may never be written into bytes owned by a field. Every outer join, aggregate and nullable column makes this reachable; nullability declared by hand must at least be checked at run time against what the server returned.

#### C2. Invalidation rules: the first `FROM` and the first `WHERE` in the text are taken as the query's

- Where: `InvalidationEmitter.java:65-71` (`FROM_CLAUSE`, `WHERE_CLAUSE`, lazy match to the first `WHERE|GROUP BY|ORDER BY|LIMIT`), `:90-95` (base table = first whitespace token).
- Each of these compiles cleanly and emits a rule that can never fire for the real tables (subscribers get stale data forever, with no diagnostic):

| Input SQL (abridged) | Generated `TABLES` / case | Why it is wrong |
|---|---|---|
| `SELECT a.id FROM alpha a WHERE a.k = $1 UNION ALL SELECT b.id FROM beta b WHERE b.k = $1` | `{"alpha"}` | `beta` changes never wake anyone |
| `SELECT t.id, (SELECT count(*) FROM comments c WHERE c.task_id = t.id) FROM tasks t WHERE board_id = $1` | `{"comments"}`, `valuesOf("board_id")` | rule is on the subquery table with a column it does not have; `tasks` is absent |
| `WITH recent AS (SELECT … FROM events e WHERE e.kind = $2) SELECT … FROM users u JOIN recent r … WHERE org_id = $1` | `{"events"}`, `valuesOf("org_id")` | CTE body taken as the query |
| `SELECT t.id, EXTRACT(epoch FROM t.created_at) AS age FROM tasks t WHERE board_id = $1` | `{"t.created_at)"}` | a function argument is taken as the table name |
| `-- tasks from one board\nSELECT t.id FROM tasks t WHERE board_id = $1` | `{"one"}` | comment text is parsed |
| `… FROM tasks t WHERE t.board_id IN (SELECT id FROM boards WHERE owner = $1)` | `{"tasks"}`, `valuesOf("owner")` | subquery predicate attributed to the outer table; `boards` absent |
| `… FROM tasks, boards WHERE owner = $1 AND boards.id = tasks.board_id` | `{"tasks,"}` | comma join: table name includes the comma |
| `… WHERE t.title <> 'no limit' AND t.board_id = $1` | no rule (NOTE only) | keyword inside a string literal ends the WHERE |

- Evidence: REPRODUCED (`q_Union`, `q_Scalar`, `q_Cte`, `q_Extract`, `q_Comment`, `q_SubIn`, `q_Comma`, `q_Literal`; see each `out/gen/t/*Invalidation.java`).
- Required property: the set of tables a live query depends on must come from Postgres (plan or catalog of the prepared statement), or from an explicit declaration that is checked against it. A query the tool cannot analyse must be a compile error, never a rule. No regex over SQL text.

#### C3. Invalidation rules: any join not spelled exactly `JOIN table alias ON a.x = b.y` is dropped

- Where: `InvalidationEmitter.java:67-69` (`JOIN_CLAUSE`).
- Each compiles and emits a rule that omits the joined table, so a change to that table never reaches subscribers:

| Join spelling | Generated |
|---|---|
| `JOIN boards AS b ON b.id = t.board_id` | `TABLES = {"tasks"}` |
| `JOIN public.boards b ON …` | `TABLES = {"tasks"}` |
| `JOIN boards b USING (board_id)` | `TABLES = {"tasks"}` |
| `JOIN users u ON lower(u.email) = t.assignee` | `TABLES = {"tasks"}` |
| `FROM tasks JOIN boards ON boards.id = tasks.board_id WHERE owner = $1` (no aliases) | `TABLES = {"tasks"}`, `valuesOf("owner")` — base alias is parsed as the word `JOIN`, and `owner` (a `boards` column) is read off `tasks` |
| third join without alias: `… JOIN boards b ON … JOIN orgs ON orgs.id = b.org_id` | `{"boards","tasks"}` — `orgs` silently missing |

  `LATERAL`, derived tables, `NATURAL`/`CROSS JOIN`, and a self-join hidden behind any of these spellings are dropped the same way (READ-ONLY for those; same regex). The self-join rejection (`:124-136`) only sees joins the regex matched.
- Evidence: REPRODUCED (`q_JoinAs`, `q_JoinSchema`, `q_JoinUsing`, `q_JoinFn`, `q_JoinNoAlias`, `q_ThirdNoAlias`).
- Required property: as C2. In addition, every relation the query reads must appear in the rule or the build fails; "fewer tables than the query reads" must be unrepresentable.

#### C4. Invalidation rules: the parameter predicate is misread

- Where: `InvalidationEmitter.java:100-111`.
- Scenarios, all compiling, all emitting a rule:
  - `… WHERE t.a=$2 AND … AND t.status = $10 AND t.board_id = $1` → `valuesOf("status")`. The pattern `=\s*\$1` matches the prefix of `$10`. Buckets are keyed by the first parameter (a board id) and the rule returns status values, so it never matches a bucket.
  - `WHERE t.assignee = $1 OR t.reporter = $1` → `valuesOf("assignee")` only. A change to a row where the subscriber is the reporter does not wake them.
  - `WHERE NOT (t.board_id = $1)` → `valuesOf("board_id")`: wakes exactly the one bucket whose result did not change and none of those that did.
  - Unqualified column: attributed to the base alias whatever table owns it (`q_JoinNoAlias`, `q_SubIn`).
  - `WHERE e.dept = $1 AND e.salary > (SELECT avg(x.salary) FROM employees x)` → `valuesOf("dept")`. A salary change in any department moves the average and so changes every department's result; only the changed row's department is woken (`q_SelfSub`).
  - `$1 = t.board_id`, `= ANY($1)`, `HAVING … = $1`, `lower(t.x) = $1`, `>= $1` → no rule, NOTE only (see H7).
  - Only `$1` is ever considered. A query with two parameters gets a rule keyed on one; the live protocol (`"<Query>:<param>"`) has room for one. Nothing rejects a two-parameter live query.
- Evidence: REPRODUCED (`q_Dollar10`, `q_OrTwice`, `q_Negated`, `q_Reversed`, `q_SecondParam`, `q_Having`).
- Required property: the invalidation key must be declared (or derived from the server's analysis), not inferred from the first textual `= $1`. If precise invalidation cannot be proven sound for a predicate, fall back to table-level invalidation (re-run for every subscriber of the query) — over-notify, never under-notify.

#### C5. The shared binary layout carries no version; an old TypeScript reader returns wrong values without an error

- Where: `PgTypeProcessor.java:816-857` (offsets baked into the `.ts` file), `monolith-helidon/.../WsResults.java` and `clients/typescript/src/frame.ts` (frame = `[count]([len][row])*`, no layout id), `clients/typescript/src/live.ts` (subscribe sends only `Query:param`).
- Scenario 1: v1 `record Task(UUID id, String title, boolean done, String assignee)`; server deploys v2 with `int priority` inserted before `assignee`. The v1 browser reader returns `assignee = "w�…write reportuday"` (bytes of other fields).
- Scenario 2: server adds `@PgNull` to `assignee`. A one-byte bitmap is inserted at offset 0 and every offset shifts. The v1 reader returns `id = 00001122-3344-5566-7788-99aabbccddee` for a row whose id is `00112233-4455-6677-8899-aabbccddeeff`, `assignee = ""`, no exception. `subarray` clamps out-of-range slices silently.
- Even an append at the end shifts everything once the component count crosses a multiple of 8 on a record with a bitmap (READ-ONLY, `:140`).
- Evidence: REPRODUCED (`evo1`, `evo2`, `evo3`, `ts/probe.ts` under Node 22).
- Required property: every frame (or the subscription handshake) carries a layout fingerprint that the generated reader checks before decoding; mismatch is an explicit error the client can act on (reload). Decide and state the evolution rule (e.g. append-only with a fixed-size bitmap), and enforce it at build time.

### High

#### H1. Record and SQL result are not reconciled at run time either: column count and type are unchecked

(The missing build-time schema check is known; this is what happens afterwards.)

- Where: `PgBridge.java:28` (`n = off.length`, never compared with the result's column count), `:48` (only check is byte width of fixed columns); generated `run(Arena, MemorySegment, Object...)` at `PgTypeProcessor.java:232`.
- Scenarios:
  - Fewer SELECT columns than components (`SELECT id` into `(UUID id, String title)`): libpq prints `column number 1 is out of range 0..0` to stderr, `PQgetisnull` returns 1, the bridge sets a null bit → `id()` returns `02112233-…` (corrupted), `title()` is `""`.
  - More SELECT columns than components: extras ignored silently.
  - Same-width swap (`SELECT big, created` into `(Instant created, long big)`): `created = 2000-01-01T00:00:00.000042Z`, `big = 820540800000000`.
  - `float8` 1.5 into `long`: `4609434218613702656`.
  - Any variable-width type into any other (`bytea`/`text`/`jsonb`/`numeric`/arrays): no check at all; `text` into `Json` fails only when the accessor is called.
  - Only a fixed-width size mismatch is caught (`sum(bigint)` → numeric into `long` throws a clear `IllegalStateException`).
  - Parameters: `Object...`, no arity or type check, parameter OIDs not sent. A `Long` bound to a `timestamptz` or `float8` parameter is accepted by the server as 8 valid bytes (READ-ONLY, `PgParam.java`). The Javadoc on `PgQuery` calls `run` "typed"; it is not.
- Evidence: REPRODUCED for the result side (`rt`, lines "Fewer", "More", "Swapped", "float8", "sum"); READ-ONLY for parameters.
- Required property: on first execution of a prepared statement, compare the server's row description (column count and type OIDs) and parameter description with the generated layout and fail the call on any difference. Generate a typed `run` signature from the parameter list.

#### H2. Generated tables have no primary key or replica identity: writes fail once live queries are on, and deletes cannot invalidate

- Where: `PgTypeProcessor.java:609-626`, `:805-812` (columns + `NOT NULL` only); `Wal.java:52` (`CREATE PUBLICATION … FOR ALL TABLES`).
- Scenario: `@Audited @PgType record Doc(UUID id, String title, @PgNull String body)` → `CREATE TABLE doc (id uuid NOT NULL, title text NOT NULL, body text)`. With a `FOR ALL TABLES` publication present:
  `UPDATE doc …` → `ERROR: cannot update table "doc" because it does not have a replica identity and publishes updates`; `DELETE` fails the same way. Two rows with the same `id` insert fine. `@AccessControlled(id = …)` keys grants on a column that is not unique.
- The generated rules read old column values (`valuesOf` "old + new under REPLICA IDENTITY FULL", `PgInvalidationRule.java`), but nothing generated sets `REPLICA IDENTITY FULL`, and no generated artifact states which columns a rule needs in the WAL.
- Evidence: REPRODUCED in Postgres 18 (`t_plain/out/sql/doc.sql`).
- Required property: the model must express a primary key (and unique/foreign keys); a table read by a live query must be generated with a replica identity that carries every column its rules read, and the runtime should verify this at startup.

#### H3. Identifiers are interpolated unquoted and unvalidated into DDL, Java and file names

- Where: `PgTypeProcessor.java:620-626`, `:652`, `:673-694`, `:773-802`, `:808` (DDL); `:640`, `:854` (file names from `@PgType.value`); `InvalidationEmitter.java:218`, `:254-261` (table and column names into Java string literals); `:1080-1092` (`snake`).
- Scenarios:
  - `@PgType record User(UUID id, String order, String group, String userID)` → `CREATE TABLE user (… order text NOT NULL, group text NOT NULL, user_i_d text NOT NULL)`. Postgres: `syntax error at or near "order"`, `… near "user"`. `userID` becomes `user_i_d`.
  - `@Audited @PgType("app.accounts")` with `@Tenant` → `CREATE POLICY app.accounts_tenant_isolation …`, `CREATE TRIGGER app.accounts_audit_write …`: three syntax errors; outside a transaction the table is left with RLS forced and no policy.
  - `@PgQuery("SELECT t.id FROM \"Tasks\" t WHERE t.board_id = $1")` → generated `TABLES = {""Tasks""}` and `case ""Tasks"":` — the generated class does not compile (5 javac errors in a file the developer did not write).
  - `FROM Tasks T WHERE T.Board_Id = $1` → `case "Tasks": valuesOf("Board_Id")`; Postgres reports `tasks`/`board_id`, so the rule never fires. `FROM public.tasks t` → `case "public.tasks"`; the WAL decoder discards the namespace (`PgOutput.java:49`), so it never fires. Conversely, two tables with the same name in different schemas are indistinguishable to every rule.
  - `@PgType("x (a int); DROP TABLE users; --")` is written verbatim into the DDL and used as the file name; `"../x"` escapes `sqlDir`. Developer-controlled, so robustness rather than attack, but nothing validates it.
- Evidence: REPRODUCED (`t_reserved` + Postgres, `t_schema` + Postgres, `q_Quoted`, `q_Upper`, `q_SchemaBase`, `t_inject`, `t_path`).
- Required property: one identifier type with a validated grammar; always emitted quoted in SQL and escaped in Java/TypeScript; schema is a separate component; derived object names (policies, triggers, files) are built from the unqualified name; name mapping is explicit and reversible (`@Column("user_id")`), not a lossy `snake()`.

#### H4. Generated DDL is create-only: not idempotent, not a migration, never updated safely

- Where: `PgTypeProcessor.java:609-643`.
- Scenario: apply `doc.sql` twice → `type "doc_t" already exists`, `relation "doc" already exists`, … Add a component to the record → the file is regenerated as a different `CREATE TABLE`; there is no diff, no `ALTER`, no ordering between files, no foreign keys to order. Rename or delete the record → the old `.sql`/`.ts` stay on disk (`inc/`: `a.sql b.sql c.sql` after renaming B to C) because they are written with `Files.writeString`, not through the `Filer`.
- The `Migrator` checksums migration files, so regenerating a file that was already applied is reported as edited history (docs, `guides/migrations.md`); the docs tell the developer to hand-write the `ALTER`. The generated DDL is therefore usable exactly once per table.
- The `<name>_t` composite type is created for every table and referenced by nothing.
- Evidence: REPRODUCED (second apply; stale files).
- Required property: decide whether the tool owns the schema. If yes: generate versioned, ordered, forward-only migrations from the diff between the previous and current model. If no: generate nothing and verify the model against the database. The current middle ground misleads.

#### H5. `schema.lock` does not protect what the docs say it protects

- Where: `PgTypeProcessor.java:76`, `:102-104`, `:953-970`; docs `concepts/index.md:23`, `guides/migrations.md:109-113`, `CONTRIBUTING.md:31`.
- Facts:
  - No CI step compares it. `.github/workflows/ci.yml` runs `mvn -Pci clean verify`; no `schema.lock` is committed anywhere; the example does not set `lockDir`.
  - The file is rebuilt from the records seen in the current javac invocation. Compile A and B → 2 entries; recompile only B (what an IDE or incremental build does) → the file contains B only.
  - Two records with the same table name (`a.Item`, `b.Item`) both produce `type item` entries, and `item.sql`/`item.ts` are silently overwritten by whichever ran last.
- Evidence: REPRODUCED (`inc/`, `t_dup/`); CI absence READ-ONLY.
- Required property: the lock (or whatever replaces it, see C5) is verified by the build itself — the processor fails compilation when the computed layout differs from the committed one without an explicit version bump — and is computed per type, so partial compilation cannot truncate it. Duplicate logical names are a compile error.

#### H6. An `@Encrypted` column read through `@PgQuery`/`@PgProjection` can never be decrypted

- Where: `PgTypeProcessor.java:168-169` (`table` = the record's own name), `:407-409` (`cryptoContext`).
- Scenario: `@PgType record Patient(UUID id, @Encrypted String ssn)` encrypts with AAD `"patient.ssn"`. `@PgQuery("SELECT p.id, p.ssn FROM patient p WHERE p.id = $1") record SecretView(UUID id, @Encrypted String ssn)` generates `PgCrypto.decrypt(_raw, "secret_view.ssn")`. AES-GCM authentication fails on every row. The same happens for a column alias or an explicit `@PgType("…")` name that differs between writer and reader.
- Evidence: generated text REPRODUCED (`t_encq/out/gen/SecretViewReader.java:37`); the decrypt failure is READ-ONLY from `PgCrypto.java:68-93` (context is the AAD).
- Required property: the encryption context is a property of the stored column, declared once and referenced by every reader of that column; it cannot be derived from the reading record's name.

#### H7. "Could not derive a rule" is a compiler NOTE, and partial rules are emitted

- Where: `PgTypeProcessor.java:197-200`; `InvalidationEmitter.java:153` (`if (path == null) continue;`).
- Scenario: any query in C4's "no rule" list compiles with only `Note: … (skipped)`. `<Name>Query` is still generated; the developer registers it with `LiveQueryWsListener`; subscribers receive the first result and never an update. A joined table with no path to the parameter is listed in `TABLES` but gets no `case`, so it falls to `default: return Set.of()`. A view (`FROM task_view v`) gets a rule on the view name, which never appears in the WAL (`q_View`).
- Evidence: REPRODUCED (`q_Reversed`, `q_SecondParam`, `q_Having`, `q_Literal`, `q_View`); the disconnected-table case is asserted as desired behaviour by the existing test `aTableThatCannotReachTheParamIsSkippedFromTheRule`.
- Required property: a query used live must have a complete rule or fail the build; a query not meant to be live must say so explicitly. Unknown relations fall back to table-level invalidation.

### Medium

#### M1. Legal Postgres values that throw late, or decode differently in Java and TypeScript

- Where: `PgTypeProcessor.java:374-390` (temporal read), `:547-560` (temporal write), `PgCodec.java` (arrays, numeric), `clients/typescript/src/codec.ts`.
- REPRODUCED (`rt`, `ts/probe.ts`), same row bytes on both sides:

| Value | Java reader | TypeScript reader |
|---|---|---|
| `int[] '{1,NULL,3}'` | `IllegalStateException: int4[] element length -1` | `RangeError` (reads misaligned) |
| `text[] '{{a,b},{c,d}}'` | `BufferUnderflowException` | returns `["\0\0", "\0\x01a\0\0\0\x01b…"]` — garbage, no error |
| `numeric 'NaN'` | `UnsupportedOperationException` | `"NaN"` |
| `time '24:00:00'` | `DateTimeException` | `86400000000n` |
| `timestamptz 'infinity'` | `+294277-01-09T04:00:54.775807Z` | `9223372036854775807n` |
| `date 'infinity'` | `+5881610-07-11` | `2147483647` |

  Java exceptions surface at accessor call time, after `run` returned and usually while a frame is being built, not at query time.
- Builder side: `Instant.MAX` → stored as `-171978-09-23…` (silent `long` overflow); `LocalDate.MAX` → `+466210-05-14` (silent `int` cast); nanoseconds below a microsecond are dropped silently; `OffsetDateTime` offsets are discarded on write and come back as UTC.
- READ-ONLY: `decodeJsonb` in TypeScript uses `JSON.parse`, so integers above 2^53 inside jsonb lose precision while Java returns the exact text.
- Required property: for each supported Postgres type, an explicit table of the full value domain and what each side does for every special value; both decoders driven from one shared set of golden byte vectors; range errors raised when writing, not wrapped.

#### M2. Component names collide with generated members

- Where: `PgTypeProcessor.java:328`, `:342`, `:475`, `:838-845`, `:1052-1056`.
- Scenarios: `record Chunk(int seg, byte[] bytes)` → `method bytes() is already defined in record ChunkReader` (error in generated source). `@PgProjection record KV(String k, String v)` → the TypeScript class has a field `v` and a method `v()`; under Node `kv.v()` throws `TypeError: kv.v is not a function` (`buf`, `from`, `isNull` collide the same way). A record nested in a class (`app.Outer.Inner`) → `package app.Outer clashes with class of same name`.
- Evidence: REPRODUCED (`t_seg`, `t_kv` + `ts/probe.ts`, `t_nested`).
- Required property: generated members live in a namespace user names cannot reach (prefix or nested holder); the processor resolves the package with `Elements.getPackageOf` and rejects or supports nested records deliberately.

#### M3. Join back-reference lookups run without the session context the generated RLS policies require (READ-ONLY)

- Where: generated call `PgInvalidate.resolve(pool, …)` (`InvalidationEmitter.java:258-261`) against policies from `PgTypeProcessor.java:646-654` (`FORCE ROW LEVEL SECURITY`, `current_setting('app.tenant', true)`).
- Scenario: `boxes` is a `@Tenant` table; the rule for `widgets` runs `SELECT b.region FROM boxes b WHERE b.id = $1` on a pooled connection with `app.tenant` unset. Unless the pool role bypasses RLS, the lookup returns no rows and joined-table changes wake nobody. Not run; needs confirmation by the security/reactive reviewers.
- Also: lookups read current state after commit and return text; the bucket key is the client's raw string compared with Postgres text output (`ABC…` vs `abc…` for a UUID). The rule interface says nothing about canonical form.
- Required property: the identity under which invalidation lookups run is specified and tested together with RLS; parameter values are canonicalised by type on both sides of the bucket map.

#### M4. The same component means different things in Java and TypeScript

- Where: `PgTypeProcessor.java:878-880`, `:898-912`.
- `Instant`/`LocalDateTime`/`OffsetDateTime`/`LocalTime` → Java gets `java.time`; TypeScript gets a raw `bigint` of microseconds since 2000-01-01 (not the Unix epoch). `LocalDate` → a `number` of days since 2000-01-01. `@Encrypted String` → `Uint8Array` ciphertext. The header comment says "ISO formatting is deferred". A client that does `new Date(Number(x))` is wrong by 30 years and a factor of 1000.
- Evidence: generated text REPRODUCED (`rt/out/ts/odd.ts`).
- Required property: each type's TypeScript representation is specified and decoded (or branded so it cannot be mistaken for a Unix timestamp).

#### M5. Processor diagnostics and robustness

- Where: `PgTypeProcessor.java:108-116`, `:147-154`, `:95-101`.
- REPRODUCED:
  - A type-use annotation breaks mapping: `record Tagged(@NonNull String name)` → `unsupported component type 'java.lang.@Tagged.NonNull String'` (mapping is by `TypeMirror.toString()`), so JSpecify-style nullness annotations cannot be used on these records.
  - One error per record per compile (first unsupported component only), reported at the record, not the component.
  - The "Supported:" list in the error and the `@PgType` Javadoc omit `BigDecimal`, `Json` and the array types that are supported.
  - `@PgType @PgQuery` on one record → `codegen I/O failed: javax.annotation.processing.FilerException: Attempt to recreate a file for type BothReader`.
  - `record Empty()` → `CREATE TABLE empty ( );` accepted.
- No uncaught exception that crashes javac was found; unsupported types (`Optional`, enums, `UUID[]`, `char`, `byte`, `List`, generics) are rejected with a compile error, which is the right behaviour.
- Required property: map on `TypeKind`/`TypeElement`, not strings; report every problem at its own element; validate annotation combinations up front.

### Low

#### L1. `@PgType` has no generated path to or from the database

`PgTypeProcessor.java:439-531`: `<Name>Builder.of(...)` produces Monolith-layout bytes, not statement parameters. No `INSERT`, `SELECT` or column list is generated for a `@PgType`; the docs never show a builder result reaching Postgres; the example writes with hand-written SQL and `PgParam.bind`. "The generated builder encrypts on write" (encryption guide) is true only of an in-memory segment. `of(...)` is positional (19 arguments in the all-types fixture, many of the same type). READ-ONLY. The rebuild should either generate the write path or drop the builder.

#### L2. Copies per row; no validation of a row buffer before use

`PgBridge.row` copies each cell out of libpq, then again into the row buffer; `run` materialises every row; `String`/array accessors copy again on each call; the example copies once more with `seg.toArray`. Readers are immutable over a heap segment, so they are thread-safe, and the JVM bounds-checks every access (a truncated segment throws `IndexOutOfBoundsException`), but nothing validates a var-length header: a header pointing into the fixed area is decoded as text (REPRODUCED, `rt` "var header pointing into fixed area"), and the TypeScript reader's `subarray` clamps silently. The rebuild should validate a row once (length ≥ fixed size, every offset+length inside the tail) and say whether readers are views or copies.

---

## Worth keeping

1. **Record as the single declaration** for a result shape, with the SQL on the same declaration (`@PgQuery`). The idea is sound; what is missing is the server confirming it.
2. **Row layout = fixed area with Postgres binary values in place + offset/length headers + tail.** Round-trip through the generated builder and reader is correct for every supported type across ordinary values, including negative epochs and pre-1970 instants (REPRODUCED, `rt` "ROUNDTRIP"/"ALLNULL"). Big-endian, 1-byte aligned, no decoding on the server for pass-through to the browser.
3. **Generating the TypeScript reader from the same model**, `bigint` for `int8`, `string` for `numeric`. Keep; add the fingerprint (C5) and golden vectors (M1).
4. **Compile error for unsupported types** rather than a guessed layout; `@PgNull` on a primitive rejected.
5. **Rejecting what cannot be handled** — the self-join rejection and its error text are the right instinct. It needs to be the default for everything not understood (H7).
6. **Back-reference idea for joins**: on a change to a joined table, resolve the key to the affected parameter values with a bound-parameter lookup. Correct on the shapes it does parse (`q_LeftJoinAgg`, the two IT fixtures). Keep the idea; derive the join graph from a real source.
7. **The width check in `PgBridge`** with its message naming the cause. Extend it to count, type and NULL (C1, H1).
8. **`@AccessControlled` fail-closed validation at compile time** (no relations and no opt-in → error). The generator-side shape is good; semantics are the security reviewer's.
9. **Metadata arrays on the reader** (`OFFSET`, `WIDTH`, `PG_TYPE`, `NULLABLE`) — a generic bridge driven by generated constants keeps generated code small.

---

## Test cases to carry over (as a checklist, re-expressed against behaviour)

From `PgTypeProcessorTest`:

- every supported type generates all artifacts (`everyColumnTypeGenerates…`) — carry over, but as compile + round-trip
- nullable variants of every type (`nullableBoxedColumnsGetANullBitmap`)
- fixed-only record has no bitmap (`aFixedOnlyRecordHasNoBitmapOrTail`)
- explicit table/projection name honoured
- projection generates a reader and no builder/DDL
- default-package record
- direct parameter on base table; aliased with `AS`; joined parameter; multi-hop join; join written child-key-first
- self-join rejected at compile time
- unknown alias → no rule (should become: compile error)
- `@PgType`/`@PgProjection`/`@PgQuery` on a non-record rejected; unsupported type rejected; `@Encrypted` on non-String rejected; `@PgNull` on primitive rejected; `@Tenant` on other types rejected
- encryption context is `table.column`; ciphertext stays bytes in TypeScript
- all `Compliance` cases (per-command policies, fail-closed empty relation list, literal escaping of relation/resource, RESTRICTIVE tenant policy, `where` validation, unknown id column) — as inputs; expected outputs belong to the security spec
- unwritable output directory is a compile error, not a crash
- output directories optional

From `RuntimeIT`: NULL column read through a generated reader; rule resolves direct and joined parameters; change on an unrelated table yields nothing; a quote inside a key value is data.

From `clients/typescript/src/codec.test.ts`: jsonb version byte; numeric precision and special values; empty arrays; `text[]` with NULL elements.

New cases this review adds (each has a fixture under `review-probes/`): everything in C1–C5 and H1–H7 tables; `$10`; reserved-word and mixed-case names; schema-qualified names; component names `seg`/`bytes`/`v`/`buf`; nested record; duplicate table name; type-use annotation; old reader vs new layout; `int[]` with NULL; multi-dimensional array; `NaN`; `24:00:00`; `infinity`; `Instant.MAX`; DDL applied twice; UPDATE under a `FOR ALL TABLES` publication; partial recompilation.

---

## Tests that prove little

The codegen test compiles with `-proc:only` and filters out `cannot find symbol`/`does not exist` errors (`PgTypeProcessorTest.java:62-66`). **No test compiles generated Java from this module, no test type-checks or runs a generated `.ts` file, and no test executes generated DDL.** Consequences:

- `everyColumnTypeGeneratesAReaderBuilderSqlTsAndLock` (:129) — asserts files exist and three substrings. Passes if every offset is wrong.
- `nullableBoxedColumnsGetANullBitmap` (:150) — asserts the text `private boolean isNull(int ordinal)` is present. Passes if no accessor calls it.
- `theTypeScriptReaderDecodesJsonbNumericAndArrays` (:195) — string `contains` on the `.ts`; the file is never parsed. `KV.v()` (M2) and the import path are untested.
- `anAliasedParamIsResolved` (:250), `aMultiHopJoinChainsTheBackReference` (:270, asserts the output contains the word `JOIN`), `aQueryInTheDefaultPackage…` — assert that a rule file exists, not what it says.
- `aBaseTableFollowedByBareAsKeyword` (:563) — feeds invalid SQL (`FROM widgets AS WHERE …`) and asserts a rule is generated. It pins a parser accident.
- `aTableThatCannotReachTheParamIsSkippedFromTheRule` (:581) — asserts the silent-stale behaviour of H7 as correct.
- `javaStringLiteralEscapesEveryControlCharacter` (:656) — five characters, checked with `contains`; never compiles the literal.
- `typeSwitchesRejectAnUnmappedTypeDefensively` (:667), `bfsAndEdgeBetweenReturnNullWhenDisconnected` (:679), `edgeBetweenRejectsAPartialMatchInEitherDirection` (:687) — reflective calls into private methods with states the processor cannot produce; they exist to colour unreachable branches.
- `ComplianceIT` — runs hand-written DDL that "mirrors what `PgTypeProcessor` generates" (:30) and differs from it (`CREATE OR REPLACE`). The generated DDL itself never meets Postgres; that is how H2 and H3 survive.
- `RuntimeIT.invalidationRulesResolveParams` — the only place generated rules run, on two queries written in exactly the one spelling the regex accepts.
- No `@PgType` builder is compiled anywhere in the repository; the two IT fixtures are both `@PgQuery`.

**What 100% line and branch coverage does not show here.** The gate measures the generator's own lines. Every branch of `parseQuery` is executed, yet of the 27 SQL shapes probed (`q_*`), 20 produce a wrong rule, 1 an uncompilable class, 5 no rule, and 1 a correct rule. Coverage is of the code that prints text; none of the printed text (Java, TypeScript, SQL) is itself compiled, executed or covered, and the input space (SQL, names, value domains) is sampled at one point per branch. `PgBridge` is fully covered and still corrupts a row on NULL (C1), because no test puts a NULL into a column that is not `@PgNull`.
