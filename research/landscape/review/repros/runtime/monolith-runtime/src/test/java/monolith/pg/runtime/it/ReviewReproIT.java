package monolith.pg.runtime.it;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import monolith.pg.runtime.Migrator;
import monolith.pg.runtime.Migrator.Migration;
import monolith.pg.runtime.MonolithEvent;
import monolith.pg.runtime.Observability;
import monolith.pg.runtime.Pg;
import monolith.pg.runtime.PgBridge;
import monolith.pg.runtime.PgCodec;
import monolith.pg.runtime.PgParam;
import monolith.pg.runtime.PgPool;
import monolith.pg.runtime.PgSqlException;
import monolith.pg.runtime.PreparedCache;
import monolith.pg.runtime.Result;
import monolith.pg.runtime.Tx;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ReviewReproIT {

  private static final String CONNINFO = System.getenv("MONOLITH_TEST_CONNINFO");
  private static MemorySegment admin;

  @BeforeAll
  static void connect() {
    try (Arena a = Arena.ofConfined()) {
      admin = Pg.connect(a, CONNINFO).getOrThrow();
    }
  }

  @AfterAll
  static void close() {
    Pg.finish(admin);
  }

  private static void say(String test, String msg) {
    System.out.println("RV|" + test + "| " + msg);
  }

  private static String attempt(Supplier<Object> s) {
    try {
      return String.valueOf(s.get());
    } catch (Throwable t) {
      return "THROWN " + t.getClass().getSimpleName() + ": " + firstLine(t.getMessage());
    }
  }

  private static String firstLine(String s) {
    return s == null ? "null" : s.lines().findFirst().orElse("");
  }

  private static void exec(MemorySegment c, String sql) {
    try (Arena a = Arena.ofConfined()) {
      Pg.exec(a, c, sql).getOrThrow();
    }
  }

  private static Result<Void> tryExec(MemorySegment c, String sql) {
    try (Arena a = Arena.ofConfined()) {
      return Pg.exec(a, c, sql);
    }
  }

  private static String text(MemorySegment c, String sql) {
    try (Arena a = Arena.ofConfined()) {
      Result<List<String>> r = Pg.textColumn(a, c, sql);
      if (r instanceof Result.Failure<List<String>> f) return "FAILURE " + firstLine(f.error());
      return String.valueOf(r.getOrThrow());
    }
  }

  private static String describe(Result<?> r) {
    if (r instanceof Result.Failure<?> f) {
      String state = f.cause() instanceof PgSqlException s ? s.sqlState() : "-";
      return "Failure[sqlstate=" + state + "] " + firstLine(f.error());
    }
    return "Success";
  }

  private static String cached(MemorySegment c, String sql, Object... params) {
    try (Arena a = Arena.ofConfined()) {
      Result<MemorySegment> r = PreparedCache.execute(a, c, sql, PgParam.bind(a, params));
      if (r.isSuccess()) Pg.clear(r.getOrThrow());
      return describe(r);
    }
  }

  @Test
  void poolDoubleRelease() {
    try (PgPool pool = new PgPool(CONNINFO, 2, Duration.ofMillis(300))) {
      MemorySegment a = pool.lease().getOrThrow();
      MemorySegment b = pool.lease().getOrThrow();
      pool.release(a);
      pool.release(a);
      MemorySegment c = pool.lease().getOrThrow();
      MemorySegment d = pool.lease().getOrThrow();
      say("poolDoubleRelease", "two concurrent leases share one PGconn: " + (c.address() == d.address())
          + " (b still leased: " + (b.address() != c.address()) + ")");
      say("poolDoubleRelease", "releasing b into the now-full queue: " + attempt(() -> {
        pool.release(c);
        pool.release(b);
        return "accepted";
      }));
    }
  }

  @Test
  void poolSlotLostWhenReopenFails() {
    exec(admin, "DROP ROLE IF EXISTS rv_tmp");
    exec(admin, "CREATE ROLE rv_tmp LOGIN");
    String conninfo = CONNINFO.replace("user=postgres", "user=rv_tmp");
    try (PgPool pool = new PgPool(conninfo, 1, Duration.ofMillis(500))) {
      MemorySegment c = pool.lease().getOrThrow();
      String pid = text(c, "SELECT pg_backend_pid()").replace("[", "").replace("]", "");
      exec(admin, "ALTER ROLE rv_tmp NOLOGIN");
      exec(admin, "SELECT pg_terminate_backend(" + pid + ")");
      say("poolSlotLost", "release during outage: " + attempt(() -> {
        pool.release(c);
        return "returned normally";
      }));
      exec(admin, "ALTER ROLE rv_tmp LOGIN");
      for (int i = 0; i < 3; i++) {
        say("poolSlotLost", "lease after the database is reachable again: " + describe(pool.lease()));
      }
    } finally {
      exec(admin, "DROP ROLE IF EXISTS rv_tmp");
    }
  }

  @Test
  void sessionStateAcrossLease() {
    exec(admin, "DROP ROLE IF EXISTS rv_limited");
    exec(admin, "CREATE ROLE rv_limited");
    try (PgPool pool = new PgPool(CONNINFO, 1)) {
      MemorySegment c = pool.lease().getOrThrow();
      exec(c, "SET ROLE rv_limited");
      exec(c, "SELECT set_config('app.tenant_id', 'tenant-A', false)");
      exec(c, "SET search_path = pg_temp, public");
      exec(c, "SET statement_timeout = '5s'");
      exec(c, "RESET ROLE");
      exec(c, "CREATE TEMP TABLE rv_temp (x int)");
      exec(c, "SELECT pg_advisory_lock(4242)");
      exec(c, "LISTEN rv_chan");
      exec(c, "PREPARE rv_user_stmt AS SELECT 'tenant-A secret'");
      exec(c, "SET ROLE rv_limited");
      exec(admin, "NOTIFY rv_chan, 'for-tenant-A'");
      exec(c, "SELECT 1");
      pool.release(c);

      MemorySegment n = pool.lease().getOrThrow();
      say("sessionState", "same physical connection: " + (n.address() == c.address()));
      say("sessionState", "current_user=" + text(n, "SELECT current_user"));
      say("sessionState", "app.tenant_id=" + text(n, "SELECT coalesce(current_setting('app.tenant_id', true), '<null>')"));
      say("sessionState", "search_path=" + text(n, "SHOW search_path"));
      say("sessionState", "statement_timeout=" + text(n, "SHOW statement_timeout"));
      say("sessionState", "temp table=" + text(n, "SELECT to_regclass('pg_temp.rv_temp') IS NOT NULL"));
      say("sessionState", "advisory locks held=" + text(n, "SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND pid=pg_backend_pid()"));
      say("sessionState", "listening=" + text(n, "SELECT count(*) FROM pg_listening_channels()"));
      say("sessionState", "user prepared statement survives=" + text(n, "EXECUTE rv_user_stmt"));
      say("sessionState", "notifications queued for previous lessee, drained by next=" + attempt(() -> Pg.drainNotifications(n)));
      pool.release(n);
    } finally {
      exec(admin, "DROP ROLE IF EXISTS rv_limited");
    }
  }

  @Test
  void preparedCacheAfterDdl() {
    exec(admin, "DROP TABLE IF EXISTS rv_ddl");
    exec(admin, "CREATE TABLE rv_ddl (id int PRIMARY KEY, name text)");
    exec(admin, "INSERT INTO rv_ddl VALUES (1, 'one')");
    String sql = "SELECT * FROM rv_ddl WHERE id = $1";
    try (PgPool pool = new PgPool(CONNINFO, 1)) {
      MemorySegment c = pool.lease().getOrThrow();
      say("cacheAfterDdl", "before DDL: " + cached(c, sql, 1));
      pool.release(c);
      exec(admin, "ALTER TABLE rv_ddl ADD COLUMN added int");
      for (int i = 1; i <= 3; i++) {
        MemorySegment again = pool.lease().getOrThrow();
        say("cacheAfterDdl", "lease " + i + " after ALTER TABLE ADD COLUMN: " + cached(again, sql, 1));
        pool.release(again);
      }
      say("cacheAfterDdl", "replacedCount=" + pool.replacedCount());
    }
  }

  @Test
  void preparedCacheAfterDeallocate() {
    try (PgPool pool = new PgPool(CONNINFO, 1)) {
      MemorySegment c = pool.lease().getOrThrow();
      say("cacheAfterDeallocate", "first: " + cached(c, "SELECT $1::int4 + 1", 1));
      exec(c, "DISCARD ALL");
      pool.release(c);
      for (int i = 1; i <= 3; i++) {
        MemorySegment again = pool.lease().getOrThrow();
        say("cacheAfterDeallocate", "lease " + i + " after a lessee ran DISCARD ALL: "
            + cached(again, "SELECT $1::int4 + 1", 1));
        pool.release(again);
      }
    }
  }

  @Test
  void preparedCacheStaleOnAddressReuse() {
    String sql = "SELECT $1::int4 + 41";
    int reused = 0;
    String outcome = "address never reused in 50 tries";
    for (int i = 0; i < 50; i++) {
      MemorySegment first;
      MemorySegment second;
      try (Arena a = Arena.ofConfined()) {
        first = Pg.connect(a, CONNINFO).getOrThrow();
      }
      String ok = cached(first, sql, 1);
      long address = first.address();
      Pg.finish(first);
      try (Arena a = Arena.ofConfined()) {
        second = Pg.connect(a, CONNINFO).getOrThrow();
      }
      try {
        if (second.address() == address) {
          reused++;
          outcome = "try " + i + ": first=" + ok + "; new connection at the same address: " + cached(second, sql, 1);
          break;
        }
      } finally {
        PreparedCache.forget(second);
        Pg.finish(second);
      }
    }
    say("cacheAddressReuse", outcome + " (reused=" + reused + ")");
  }

  @Test
  void txNestedCommitsOuter() {
    exec(admin, "DROP TABLE IF EXISTS rv_nested");
    exec(admin, "CREATE TABLE rv_nested (id int)");
    MemorySegment c;
    try (Arena a = Arena.ofConfined()) {
      c = Pg.connect(a, CONNINFO).getOrThrow();
    }
    try {
      Result<String> outer = Tx.tx(c, conn -> {
        tryExec(conn, "INSERT INTO rv_nested VALUES (1)").getOrThrow();
        Tx.tx(conn, inner -> tryExec(inner, "INSERT INTO rv_nested VALUES (2)")).getOrThrow();
        tryExec(conn, "INSERT INTO rv_nested VALUES (3)").getOrThrow();
        return Result.failure("outer work fails, everything must roll back");
      });
      say("txNested", "outer result: " + describe(outer) + "; rows persisted: "
          + text(admin, "SELECT coalesce(string_agg(id::text, ',' ORDER BY id), '<none>') FROM rv_nested"));
    } finally {
      Pg.finish(c);
    }
  }

  @Test
  void txReportsCommitForAbortedTransaction() {
    exec(admin, "DROP TABLE IF EXISTS rv_aborted");
    exec(admin, "CREATE TABLE rv_aborted (id int PRIMARY KEY)");
    MemorySegment c;
    try (Arena a = Arena.ofConfined()) {
      c = Pg.connect(a, CONNINFO).getOrThrow();
    }
    List<MonolithEvent> events = new CopyOnWriteArrayList<>();
    Observability.use(events::add);
    try {
      Result<String> r = Tx.tx(c, conn -> {
        tryExec(conn, "INSERT INTO rv_aborted VALUES (1)").getOrThrow();
        tryExec(conn, "INSERT INTO rv_aborted VALUES (1)");
        return Result.success("saved");
      });
      say("txAborted", "Tx result: " + describe(r) + " value=" + attempt(r::getOrThrow) + "; events=" + events
          + "; rows persisted: " + text(admin, "SELECT count(*) FROM rv_aborted"));
    } finally {
      Observability.reset();
      Pg.finish(c);
    }
  }

  @Test
  void txNullWorkLeavesTransactionOpen() {
    MemorySegment c;
    try (Arena a = Arena.ofConfined()) {
      c = Pg.connect(a, CONNINFO).getOrThrow();
    }
    try {
      say("txNull", "work returns null: " + attempt(() -> Tx.tx(c, conn -> null))
          + "; transactionStatus after (0 = idle): " + Pg.transactionStatus(c));
    } finally {
      Pg.finish(c);
    }
  }

  @Test
  void txDoesNotRetryTextColumnConflict() {
    MemorySegment c;
    try (Arena a = Arena.ofConfined()) {
      c = Pg.connect(a, CONNINFO).getOrThrow();
    }
    exec(admin, "CREATE OR REPLACE FUNCTION rv_conflict() RETURNS text LANGUAGE plpgsql AS"
        + " $$ BEGIN RAISE EXCEPTION 'conflict' USING ERRCODE = '40001'; END $$");
    try {
      int[] attempts = {0};
      Result<List<String>> r = Tx.tx(c, new Tx.Retry(3, Duration.ZERO), conn -> {
        attempts[0]++;
        try (Arena a = Arena.ofConfined()) {
          return Pg.textColumn(a, conn, "SELECT rv_conflict()");
        }
      });
      say("txTextColumn", "40001 raised through Pg.textColumn: attempts=" + attempts[0] + " result=" + describe(r));
    } finally {
      Pg.finish(c);
    }
  }

  @Test
  void paramTypeConfusion() {
    exec(admin, "DROP TABLE IF EXISTS rv_types");
    exec(admin, "CREATE TABLE rv_types (i int, f real, d date, ts timestamptz, big bigint)");
    try (Arena a = Arena.ofConfined()) {
      var p = PgParam.bind(a, "1234", 1, 7, 86_400_000_000L);
      Result<MemorySegment> r = Pg.execParamsBinary(a, admin,
          "INSERT INTO rv_types (i, f, d, ts) VALUES ($1, $2, $3, $4)", p.values(), p.lengths(), p.formats());
      if (r.isSuccess()) Pg.clear(r.getOrThrow());
      say("typeConfusion", "bind(String \"1234\" -> int, Integer 1 -> real, Integer 7 -> date, Long -> timestamptz): "
          + describe(r) + " stored: " + text(admin, "SELECT i || ' | ' || f || ' | ' || d || ' | ' || (ts AT TIME ZONE 'UTC') FROM rv_types"));
      var q = PgParam.bind(a, "abcdefgh");
      Result<MemorySegment> r2 = Pg.execParamsBinary(a, admin,
          "SELECT count(*) FROM rv_types WHERE big = $1", q.values(), q.lengths(), q.formats());
      if (r2.isSuccess()) Pg.clear(r2.getOrThrow());
      say("typeConfusion", "String \"abcdefgh\" compared to a bigint column: " + describe(r2));
      var w = PgParam.bind(a, 5);
      Result<MemorySegment> r3 = Pg.execParamsBinary(a, admin,
          "SELECT count(*) FROM rv_types WHERE big = $1", w.values(), w.lengths(), w.formats());
      if (r3.isSuccess()) Pg.clear(r3.getOrThrow());
      say("typeConfusion", "Integer 5 compared to a bigint column: " + describe(r3));
    }
  }

  @Test
  void varargsSpreadsObjectArrays() {
    try (Arena a = Arena.ofConfined()) {
      say("varargs", "bind(arena, new String[]{\"a\",\"b\"}) parameter count: "
          + PgParam.bind(a, new String[] {"a", "b"}).values().length
          + "; bind(arena, new int[]{1,2}) parameter count: " + PgParam.bind(a, new int[] {1, 2}).values().length);
      say("varargs", "List.of(1, null-containing): "
          + attempt(() -> PgParam.encode(Arrays.asList(1, null, 3)).length));
    }
  }

  @Test
  void migratorSkipsVersionZero() {
    exec(admin, "DROP TABLE IF EXISTS monolith_migrations, monolith_repeatable, rv_zero, rv_def, rv_race CASCADE");
    var r = Migrator.migrate(admin, List.of(new Migration(0, "init", "CREATE TABLE rv_zero (id int)")));
    say("migratorZero", "migrate([version 0]) -> " + attempt(r::getOrThrow) + "; table created: "
        + text(admin, "SELECT to_regclass('public.rv_zero') IS NOT NULL")
        + "; status problems: " + attempt(() -> Migrator.status(admin,
            List.of(new Migration(0, "init", "CREATE TABLE rv_zero (id int)"))).getOrThrow()));
    exec(admin, "DROP TABLE IF EXISTS monolith_migrations, monolith_repeatable, rv_zero CASCADE");
  }

  @Test
  void migratorCommitFailureThrows() {
    exec(admin, "DROP TABLE IF EXISTS monolith_migrations, monolith_repeatable, rv_def CASCADE");
    say("migratorCommit", "migration whose error surfaces at COMMIT: " + attempt(() -> describe(Migrator.migrate(admin,
        List.of(new Migration(1, "deferred", "CREATE TABLE rv_def (id int, CONSTRAINT rv_def_uq UNIQUE (id)"
            + " DEFERRABLE INITIALLY DEFERRED); INSERT INTO rv_def VALUES (1), (1)"))))));
    exec(admin, "DROP TABLE IF EXISTS monolith_migrations, monolith_repeatable, rv_def CASCADE");
  }

  @Test
  void migratorConcurrent() throws InterruptedException {
    exec(admin, "DROP TABLE IF EXISTS monolith_migrations, monolith_repeatable, rv_race CASCADE");
    var migrations = List.of(new Migration(1, "slow",
        "CREATE TABLE IF NOT EXISTS rv_race (n int); SELECT pg_sleep(1); INSERT INTO rv_race VALUES (1)"));
    List<String> outcomes = new CopyOnWriteArrayList<>();
    List<Thread> threads = new ArrayList<>();
    for (int i = 0; i < 2; i++) {
      threads.add(Thread.ofPlatform().start(() -> {
        MemorySegment c;
        try (Arena a = Arena.ofConfined()) {
          c = Pg.connect(a, CONNINFO).getOrThrow();
        }
        try {
          outcomes.add(attempt(() -> describe(Migrator.migrate(c, migrations))));
        } finally {
          Pg.finish(c);
        }
      }));
    }
    for (Thread t : threads) t.join();
    say("migratorConcurrent", "two instances migrating at startup: " + outcomes + "; rows from the migration: "
        + text(admin, "SELECT count(*) FROM rv_race"));
    exec(admin, "DROP TABLE IF EXISTS monolith_migrations, monolith_repeatable, rv_race CASCADE");
  }

  @Test
  void bridgeMissingColumnReadsAsNull() {
    try (Arena a = Arena.ofConfined()) {
      var p = PgParam.bind(a, 42);
      MemorySegment res = Pg.execParamsBinary(a, admin, "SELECT $1::int4", p.values(), p.lengths(), p.formats())
          .getOrThrow();
      try {
        say("bridge", "reader expects 2 columns, query returns 1: " + attempt(() -> {
          byte[] row = PgBridge.row(res, 0, 9, new int[] {1, 5}, new int[] {4, 4});
          return "no error, null bitmap=" + Integer.toBinaryString(row[0]);
        }));
        say("bridge", "row index past the end: " + attempt(() -> {
          byte[] row = PgBridge.row(res, 7, 9, new int[] {1, 5}, new int[] {4, 4});
          return "no error, null bitmap=" + Integer.toBinaryString(row[0]);
        }));
      } finally {
        Pg.clear(res);
      }
      var q = PgParam.bind(a, 1.5d);
      MemorySegment res2 = Pg.execParamsBinary(a, admin, "SELECT $1::float8", q.values(), q.lengths(), q.formats())
          .getOrThrow();
      try {
        byte[] row = PgBridge.row(res2, 0, 9, new int[] {1}, new int[] {8});
        say("bridge", "float8 column read through an 8-byte (long) slot: accepted, long value="
            + java.nio.ByteBuffer.wrap(row, 1, 8).getLong());
      } finally {
        Pg.clear(res2);
      }
    }
  }

  @Test
  void observerExceptionLeaksLease() {
    try (PgPool pool = new PgPool(CONNINFO, 1, Duration.ofMillis(300))) {
      Observability.use(event -> {
        throw new IllegalStateException("observer bug");
      });
      String first = attempt(() -> describe(pool.lease()));
      Observability.reset();
      say("observerLeak", "lease with a throwing observer: " + first + "; next lease: " + describe(pool.lease()));
    } finally {
      Observability.reset();
    }
  }

  @Test
  void nulTruncatesSqlAndParams() {
    exec(admin, "DROP TABLE IF EXISTS rv_nul");
    exec(admin, "CREATE TABLE rv_nul (region text)");
    exec(admin, "INSERT INTO rv_nul VALUES ('EU')");
    try (Arena a = Arena.ofConfined()) {
      say("nul", "exec(\"SELECT 1\\0 this is not sql\"): " + describe(Pg.exec(a, admin, "SELECT 1\u0000 this is not sql")));
      say("nul", "textColumnParam with key \"EU\\0-other-tenant\": "
          + Pg.textColumnParam(a, admin, "SELECT region FROM rv_nul WHERE region = $1", "EU\u0000-other-tenant").getOrThrow());
    }
  }

  @Test
  void idleConnectionKilledIsHandedOut() {
    try (PgPool pool = new PgPool(CONNINFO, 1)) {
      exec(admin, "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE pid <> pg_backend_pid()"
          + " AND datname = current_database() AND application_name = '' AND state = 'idle'");
      MemorySegment c = pool.lease().getOrThrow();
      say("idleKilled", "first statement on a leased connection whose backend died while idle: "
          + describe(tryExec(c, "SELECT 1")));
      pool.release(c);
    }
  }

  @Test
  void arraysFromServer() {
    try (Arena a = Arena.ofConfined()) {
      for (String sql : List.of("SELECT ARRAY[1, NULL, 3]::int4[]", "SELECT ARRAY[[1,2],[3,4]]::int4[]",
          "SELECT '[5:6]={7,8}'::int4[]")) {
        MemorySegment res = Pg.execParamsBinary(a, admin, sql, new MemorySegment[0], new int[0], new int[0]).getOrThrow();
        try {
          byte[] cell = Pg.getbytes(res, 0, 0);
          say("arrays", sql + " -> " + attempt(() -> Arrays.toString(PgCodec.decodeIntArray(cell))));
        } finally {
          Pg.clear(res);
        }
      }
      MemorySegment res = Pg.execParamsBinary(a, admin, "SELECT ARRAY[['ab','cd'],['ef','gh']]::text[]",
          new MemorySegment[0], new int[0], new int[0]).getOrThrow();
      try {
        byte[] cell = Pg.getbytes(res, 0, 0);
        say("arrays", "2-D text[] -> " + attempt(() -> Arrays.toString(PgCodec.decodeTextArray(cell))));
      } finally {
        Pg.clear(res);
      }
    }
  }

  @Test
  void numericAgainstServer() {
    List<String> mismatches = new ArrayList<>();
    for (String v : List.of("0", "0.00", "123", "-123.45", "0.5", "0.00005", "100.00", "1E+2", "9999.0001",
        "0.0001", "1000000000000.000001", "10000", "1E+8", "0.00010000", "99999999.99999999", "1E-20", "-0.1")) {
      BigDecimal value = new BigDecimal(v);
      try (Arena a = Arena.ofConfined()) {
        var p = PgParam.bind(a, value);
        Result<MemorySegment> r = Pg.execParamsBinary(a, admin, "SELECT $1::numeric::text, $1::numeric",
            p.values(), p.lengths(), p.formats());
        if (r instanceof Result.Failure<MemorySegment> f) {
          mismatches.add(v + " -> " + firstLine(f.error()));
          continue;
        }
        MemorySegment res = r.getOrThrow();
        try {
          String serverText = new String(Pg.getbytes(res, 0, 0), StandardCharsets.UTF_8);
          BigDecimal decoded = PgCodec.decodeNumeric(Pg.getbytes(res, 0, 1));
          if (new BigDecimal(serverText).compareTo(value) != 0 || decoded.compareTo(value) != 0) {
            mismatches.add(v + " -> server " + serverText + " decoded " + decoded);
          }
        } finally {
          Pg.clear(res);
        }
      }
    }
    say("numeric", "values that disagree with the server: " + mismatches);
    try (Arena a = Arena.ofConfined()) {
      MemorySegment res = Pg.execParamsBinary(a, admin, "SELECT 'NaN'::numeric", new MemorySegment[0], new int[0],
          new int[0]).getOrThrow();
      try {
        byte[] cell = Pg.getbytes(res, 0, 0);
        say("numeric", "NaN from the server: " + attempt(() -> PgCodec.decodeNumeric(cell)));
      } finally {
        Pg.clear(res);
      }
    }
  }
}
