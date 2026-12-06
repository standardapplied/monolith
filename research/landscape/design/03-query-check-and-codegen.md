# Design 03: build-time query check and code generation (`monolith-codegen`)

2026-11-22. Status: accepted by Uday on 2026-11-22 with two changes, both applied here: no `Optional`
anywhere, and the compliance annotations stay, on table records (section 6). Specs not yet written.

Inputs: `../review/codegen.md` (C1 to C5, H1 to H7, M1 to M5), `../review/README.md` (requirements 1,
2, 13, 19 to 21), `../PLAN.md` (properties 1 and 2), `01-core-api.md` (the `@Sql` interface and the
statement manifest, both decided 2026-11-22). The PostgreSQL behaviour in section 3 was checked on
PostgreSQL 18.7 on 2026-11-22; anything not checked is marked.

`monolith-codegen` is an annotation processor. It turns each `@Sql` interface into a generated class,
and it refuses to compile a statement that PostgreSQL itself has not accepted against the project's
schema. It depends on `monolith-wire` to talk to the check database and on nothing else.

## 1. What changes from 0.2.0

| 0.2.0 | 1.0 | Why |
|---|---|---|
| The processor never talked to a database | Every statement is described by a real PostgreSQL at build | C1, H1: a wrong type or a NULL corrupted rows at run time |
| Regular expressions read the SQL for tables, joins and predicates | Dependencies come from PostgreSQL's catalog | C2 to C4, Req 13 |
| "Could not derive a rule" was a compiler note | Anything not understood is a compile error | H7 |
| Records generated `CREATE TABLE`, create-only, no primary key | Columns are written as SQL migrations. Table records keep the compliance annotations; the build checks the record against the table and generates the protection | H2, H4, Req 20 (see section 6) |
| Identifiers were interpolated unquoted | No identifier from Java is ever placed in SQL by the generator | H3 |
| Generated code was never compiled in the processor's tests | Generated code is compiled and run against PostgreSQL in the tests | Req 21 |
| A separate binary row layout plus a TypeScript reader | Out of this module; the Java reader decodes the wire row directly. The browser layout belongs to live views (design 08), with a version (Req 19) | C5 |

## 2. What the developer sees

```java
interface Orders {
  @Sql("""
      SELECT o.id, c.name AS customer, o.status,
             coalesce(sum(li.qty * li.unit_price), 0) AS total
        FROM orders o
        JOIN customers c        ON c.id = o.customer_id
        LEFT JOIN line_items li ON li.order_id = o.id
       WHERE c.region = $1
       GROUP BY o.id, c.name, o.status""")
  Query<List<OrderSummary>> byRegion(String region);
}

record OrderSummary(UUID id, String customer, String status, BigDecimal total) {}
```

A mistake is a compile error on the annotation, with PostgreSQL's own message and its position
mapped to the line and column inside the text block:

```
Orders.java:9: error: column c.regionn does not exist (42703)
       WHERE c.regionn = $1
             ^
Orders.java:12: error: parameter 1 is text in PostgreSQL but int in Java
OrderSummary.java:3: error: column "total" may be NULL; mark the component @Nullable or @NotNull
```

## 3. The check, per statement

All of this uses the server's analysis. The statement is never executed at build time.

1. **Parse and describe.** `Parse` then `Describe` through the wire client. A syntax error, an unknown
   column, or more than one statement fails here. The reply gives the parameter type OIDs and, for
   each result column, its type OID and, for a plain column reference, the table and column it comes
   from. (Checked: parameter and result types. The origin table and column are part of the protocol's
   row description; how they behave through views is to be verified in G1.)
2. **Parameters.** The method's argument count and types must match the described parameters exactly,
   using the type table in section 4. A `@Nullable` argument may bind NULL; a plain one never does,
   and passing null to it throws before anything is sent.
3. **Dependencies.** The processor creates a temporary SQL-standard function whose body is the
   statement (`CREATE FUNCTION pg_temp.f(<described types>) ... BEGIN ATOMIC <statement>; END`) and
   reads `pg_depend`. Checked on 18.7: this records every table **and column** the statement reads or
   writes, every function it calls, and works for `UPDATE ... RETURNING`. Views appear as views and
   are expanded by following their own catalog dependencies.
4. **Statement kind.** The same step rejects everything that is not `SELECT`, `INSERT`, `UPDATE`,
   `DELETE` or `MERGE`. Checked: `SET` in such a body is refused by the server. So `@Sql` cannot carry
   session-changing commands or DDL.
5. **Opaque functions.** A called function that is not built in and not itself an SQL-standard body
   hides what it reads (checked: a PL/pgSQL function shows up only as a function). That is allowed
   for ordinary statements and recorded in the manifest. For a live view it is a compile error unless
   the method declares the hidden tables with `@Reads`.
6. **Nullability.** A result column is "never NULL" only when both hold: its origin column is
   `NOT NULL`, and its table is not on the nullable side of an outer join in the generic plan
   (`EXPLAIN (GENERIC_PLAN, FORMAT JSON)`, checked to give join types and relations with no
   execution). Everything else, including every expression, "may be NULL".
   - Component is plain, column may be NULL: compile error. The developer either marks it
     `@Nullable` or writes `@NotNull` on the component to assert it (as with `coalesce(...)` above).
   - Component is `@Nullable`, column is never NULL: allowed.
   - A `@Nullable` component must be a reference type (`Integer`, not `int`).
   - At run time the reader still checks every value. A NULL in a plain component is a
     `SchemaMismatch` failure. It can never corrupt a row (C1).
7. **Row shape.** Each result column maps to exactly one record component by name (`unit_price` to
   `unitPrice`), and each component to exactly one column. Extra, missing or duplicate names are
   errors. Order does not matter. Component types must match by the type table.
8. **Return shape.** `Query<Affected>` requires a statement with no result columns; `Query<R>` and
   `Query<List<R>>` require some. There is no none-or-one shape: for `Query<R>` no row is the
   `NotFound` failure (design 01).
9. **Record parameters.** A method may take one table record (section 6) instead of scalars, as in
   `insert(Patient p)`. Its components bind to `$1..$n` in declaration order, and the described
   parameter types must match them.

### Where the check database comes from

- The schema's source of truth is the project's ordered SQL migrations.
- The processor is given a development server (host, port, user, password through processor options
  or environment). It creates a scratch database named after the hash of the migrations, applies
  them, and reuses that database until the migrations change. A check of an unchanged project is a
  few milliseconds per statement.
- **Offline.** The results of the check are written to `monolith.lock.json` beside the sources and
  committed. With no server reachable, the build succeeds only when every statement's SQL hash and
  the migrations hash match the lock. This keeps ordinary CI builds free of a database.
- The lock is not trusted at run time. `Monolith.open` prepares every registered statement against
  the real database and compares parameter and column types with the generated code (design 01).
  A stale or edited lock is caught there.

## 4. Types

One exact Java type per PostgreSQL type. No widening, no text fallback, no guessing.

| PostgreSQL | Java |
|---|---|
| `bool` | `boolean` |
| `int2`, `int4`, `int8` | `short`, `int`, `long` |
| `float4`, `float8` | `float`, `double` |
| `numeric` | `BigDecimal` |
| `text`, `varchar` | `String` |
| `bytea` | `byte[]` |
| `uuid` | `UUID` |
| `date`, `time`, `timestamp`, `timestamptz` | `LocalDate`, `LocalTime`, `LocalDateTime`, `Instant` |
| `jsonb` | `Json` (a Monolith value type holding validated text) |
| an enum type | a Java enum with the same labels, checked at build |
| `T[]`, one dimension | `List<T>` |
| a column marked `@Encrypted` on its table record | decided in design 04 (`T`, or a `Secret<T>` with no printable form) |

Nullable values are the boxed or reference type marked `@Nullable`. `Optional` is not accepted
anywhere. Any other type is a compile error that names the column and lists the supported types.

Encrypted columns need more than a type: the reader must know the table, column and row key to bind
the associated data, and a write must know which column a value feeds. The origin information from
step 1 covers reads. The table record covers writes: a statement that writes an `@Encrypted` column
must take the table record as its parameter, so the column and the row key are known.

## 5. What is generated

For each `@Sql` interface `X`, one class `XSql implements X, StatementSet`:

- Per method: a static statement descriptor (id `package.X#method`, SHA-256 of the SQL, parameter
  OIDs, column OIDs and nullability, tables and columns read and written, opaque-function flag) and
  a method body that binds the typed arguments and returns a `Query`.
- Per row type: a reader that takes values straight from the wire row. Records are built by their
  canonical constructor; nothing is reflective, so a native image needs no configuration.
- No identifier, table name or value from Java source is ever concatenated into SQL. The SQL text is
  the annotation's constant, byte for byte.

Registration is explicit: `Monolith.open(config, new OrdersSql(), new PatientsSql())`. The runtime
executes only statements from the sets it was opened with. A hand-written `StatementSet` is possible
in Java and cannot be prevented by the type system; it is still a constant verified at start-up, and
an ArchUnit rule shipped with Monolith fails a build that contains one.

The dependency sets in the descriptors are what later modules consume: live views derive
invalidation from them (Req 13), and the ledger knows which statements read marked columns.

## 6. Schema: columns by hand, protection from table records

0.2.0 generated `CREATE TABLE` from records. It could only create, never change, and the review found
the result missing keys and unsafe to re-run. Generating correct `CREATE` and `ALTER` from record
changes is a schema-diff engine, a large product on its own, so that part is dropped. The
declarations are not.

```java
@Table("patient") @Audited
record Patient(UUID id, @Tenant String tenant, String name, @Encrypted String ssn) {}
```

- **Columns are written as SQL migrations.** One record per table declares the Java view of it.
- **The build checks the record against the real table:** every column has a component and the
  reverse, types match by the type table, nullability matches, and the table has a primary key.
- **The processor generates the protection from the annotations:** the forced tenant policy for
  `@Tenant`, the audit trigger for `@Audited`, the grant policies for `@AccessControlled`, and the
  encrypted-column registration for `@Encrypted` (whose column must be `bytea`). Policies and
  triggers can be dropped and re-created safely, unlike columns, so they are emitted as one
  repeatable migration that the migrator re-applies whenever its content changes. Identifiers in it
  come from the catalog of the check database and are quoted by the server's own `format('%I')`,
  never from Java strings.
- **It fails closed.** A table in the application's schemas with no `@Table` record fails the build.
  So does a table record that has neither a `@Tenant` component nor an explicit `@Global`.
- **Start-up verifies it again.** `Monolith.open` checks that every table record's protection is
  actually installed in the database it connected to.

Table records also serve as row types for queries and as the parameter of whole-row writes
(section 3, step 9).

The semantics of each annotation (what the policy says, what the audit trigger records, how keys
bind) belong to designs 04 and 05 and to the principal context in design 01. This document fixes
only where they are declared, that they are checked, and that their SQL is generated.

## 7. How it is proven

| Gate | What it shows |
|---|---|
| Generated code runs | Every test fixture interface is compiled by the processor inside the test, loaded, and run against PostgreSQL. No test stops at "the source text contains". |
| Error catalogue | One fixture per compile error in this document, asserting the message, the file and the mapped line and column. |
| Type matrix | For every pair in the type table: a value round-trips through generated code and the server; every wrong pairing is a compile error. |
| Nullability matrix | Inner, left, right and full joins, views, expressions, `coalesce`, aggregates: the inferred nullability is never "never NULL" for a column that can be NULL. Property-based over generated schemas and data. |
| Drift | A statement set compiled against one schema, opened against a changed one, fails at `Monolith.open`, naming the statement. |
| Table records | A record that disagrees with its table in any column, type, nullability or key fails the build; a table with no record, or with neither `@Tenant` nor `@Global`, fails the build; the generated protection, applied to a fresh database, passes the cross-tenant tests. |
| Offline | With the server stopped: an unchanged project compiles from the lock; a changed statement or migration fails. |
| Hostile input | Annotation text with quotes, semicolons, comments, NUL, dollar quoting and a second statement cannot change what runs on the check database beyond describing one statement. |
| Mutation testing | PIT on the processor; a surviving mutant in a check is a missing fixture. |

## 8. Work breakdown (each row becomes one spec)

| # | Spec | Depends on |
|---|---|---|
| G1 | Describe step: parameter and column types, column origins (including through views), error position mapping | W2 |
| G2 | Check database: scratch database keyed by migrations hash, minimal ordered-SQL applier | W2 |
| G3 | Dependency and statement-kind step (`BEGIN ATOMIC`, `pg_depend`, view expansion, opaque functions) | G1 |
| G4 | Nullability inference and the row-shape and type-table rules | G1 |
| G5 | Generator: `XSql` classes, readers, descriptors, `StatementSet` | A4, G3, G4 |
| G6 | Lock file and offline mode | G5 |
| G7 | Table records: check against the table, fail-closed rules, record parameters | G2, G4 |
| G8 | Generated protection as a repeatable migration, and its start-up verification | G7, designs 04 to 06 |

G1 and G2 can start as soon as the wire client's W2 is merged.

## 9. Exit criteria

1. Every gate in section 7 passes; no processor class is excluded from coverage.
2. `codegen.md` C1, H1, H3, H5 and H7 each have a fixture that fails when the guard is removed. C2 to
   C4 are closed by construction: the processor contains no regular expression that reads SQL.
3. The example application compiles offline from its lock and as a native image.
4. An incremental build of the example with an unchanged schema adds under one second.

## 10. Decisions (Uday, 2026-11-22)

1. Columns are hand-written SQL migrations. The compliance annotations stay, on one `@Table` record
   per table; they drive generated protection and build checks. Only table generation is dropped.
2. No `Optional`. Nullable values are plain types marked `@Nullable`; a missing single row is the
   `NotFound` failure.
3. A committed lock file for offline builds.
4. Exact type pairs only.
5. The processor creates and reuses its own scratch database on a development server.
