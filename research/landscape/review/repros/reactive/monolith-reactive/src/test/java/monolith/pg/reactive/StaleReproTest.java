package monolith.pg.reactive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import monolith.pg.runtime.ConnectionSource;
import monolith.pg.runtime.MonolithEvent;
import monolith.pg.runtime.Observability;
import monolith.pg.runtime.Pg;
import monolith.pg.runtime.PgInvalidate;
import monolith.pg.runtime.PgInvalidationRule;
import monolith.pg.runtime.PgPool;
import monolith.pg.runtime.Result;
import monolith.pg.runtime.Wal;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;

/** Review repros: each test asserts the property a live query must have; a failure is the finding. */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class StaleReproTest {

  private static final String CONNINFO = System.getenv("MONOLITH_TEST_CONNINFO");
  private static final String SLOT = "rv_repro";
  private static final Arena ARENA = Arena.ofShared();
  private static MemorySegment admin;

  private final List<MonolithEvent> events = new CopyOnWriteArrayList<>();
  private PgPool pool;
  private Invalidator invalidator;

  @BeforeAll
  static void connect() {
    admin = Pg.connect(ARENA, CONNINFO).getOrThrow();
  }

  @AfterAll
  static void disconnect() {
    Pg.finish(admin);
  }

  @BeforeEach
  void observe() {
    events.clear();
    Observability.use(events::add);
    pool = new PgPool(CONNINFO, 2, Duration.ofSeconds(2));
  }

  @AfterEach
  void tearDown() {
    if (invalidator != null) invalidator.close();
    pool.close();
    Observability.reset();
  }

  /** Verbatim shape of a generated direct rule (see WidgetsByBoxInvalidation / BoardTasksInvalidation). */
  private static PgInvalidationRule direct(String query, String table, String column) {
    return new PgInvalidationRule() {
      @Override public String query() { return query; }
      @Override public String[] tables() { return new String[] {table}; }
      @Override public Set<String> affectedParams(
          String changedTable, Function<String, Set<String>> valuesOf, PgPool pool) {
        switch (changedTable) {
          case "": return Set.of();
          default: return changedTable.equals(table) ? valuesOf.apply(column) : Set.of();
        }
      }
    };
  }

  /** Verbatim shape of the generated WidgetsByRegionInvalidation (param table direct, joined table looked up). */
  private static PgInvalidationRule joined(String query, String boxes, String widgets) {
    return new PgInvalidationRule() {
      @Override public String query() { return query; }
      @Override public String[] tables() { return new String[] {boxes, widgets}; }
      @Override public Set<String> affectedParams(
          String changedTable, Function<String, Set<String>> valuesOf, PgPool pool) {
        if (changedTable.equals(boxes)) return valuesOf.apply("region");
        if (changedTable.equals(widgets)) {
          return PgInvalidate.resolve(pool, valuesOf.apply("box_id"),
              "SELECT b.region FROM " + boxes + " b WHERE b.id = $1");
        }
        return Set.of();
      }
    };
  }

  private void start(PgInvalidationRule... rules) {
    hub = new ReactiveHub(pool, List.of(rules));
    invalidator = new Invalidator(CONNINFO, hub, SLOT);
  }

  private ReactiveHub hub;

  private AtomicInteger sub(String query, String param) {
    var fires = new AtomicInteger();
    hub.subscribe(query, param, fires::incrementAndGet);
    return fires;
  }

  private static void sql(String sql) {
    try (Arena a = Arena.ofConfined()) {
      Pg.exec(a, admin, sql).getOrThrow();
    }
  }

  private static String one(String sql) {
    try (Arena a = Arena.ofConfined()) {
      return Pg.textColumn(a, admin, sql).getOrThrow().get(0);
    }
  }

  private static boolean await(AtomicInteger counter, int target, long ms) throws InterruptedException {
    long deadline = System.nanoTime() + ms * 1_000_000L;
    while (System.nanoTime() < deadline) {
      if (counter.get() >= target) return true;
      Thread.sleep(20);
    }
    return counter.get() >= target;
  }

  @Test
  @Order(1)
  void updateMovingARowBetweenParamsUnderDefaultReplicaIdentityWakesTheOldParam() throws Exception {
    sql("DROP TABLE IF EXISTS rp_tasks; CREATE TABLE rp_tasks (id int PRIMARY KEY, board_id text NOT NULL, title text)");
    start(direct("Tasks", "rp_tasks", "board_id"));
    var a = sub("Tasks", "A");
    var b = sub("Tasks", "B");
    sql("INSERT INTO rp_tasks VALUES (1, 'A', 't')");
    assertTrue(await(a, 1, 5000), "control: insert wakes A");
    sql("UPDATE rp_tasks SET board_id = 'B' WHERE id = 1");
    assertTrue(await(b, 1, 5000), "control: the move wakes the new board B");
    assertTrue(await(a, 2, 2000), "board A lost a row but its subscriber was never woken; A fires=" + a.get());
  }

  @Test
  @Order(2)
  void deleteUnderDefaultReplicaIdentityWakesTheSubscriber() throws Exception {
    sql("DROP TABLE IF EXISTS rp_tasks; CREATE TABLE rp_tasks (id int PRIMARY KEY, board_id text NOT NULL, title text)");
    start(direct("Tasks", "rp_tasks", "board_id"));
    var a = sub("Tasks", "A");
    sql("INSERT INTO rp_tasks VALUES (1, 'A', 't')");
    assertTrue(await(a, 1, 5000), "control: insert wakes A");
    sql("DELETE FROM rp_tasks WHERE id = 1");
    assertTrue(await(a, 2, 2000), "a row of board A was deleted but nobody was woken; A fires=" + a.get());
  }

  @Test
  @Order(3)
  void truncateWakesTheSubscriber() throws Exception {
    sql("DROP TABLE IF EXISTS rp_tasks; CREATE TABLE rp_tasks (id int PRIMARY KEY, board_id text NOT NULL, title text);"
        + " ALTER TABLE rp_tasks REPLICA IDENTITY FULL");
    start(direct("Tasks", "rp_tasks", "board_id"));
    var a = sub("Tasks", "A");
    sql("INSERT INTO rp_tasks VALUES (1, 'A', 't')");
    assertTrue(await(a, 1, 5000), "control: insert wakes A");
    sql("TRUNCATE rp_tasks");
    assertTrue(await(a, 2, 2000), "TRUNCATE emptied board A but nobody was woken; A fires=" + a.get());
  }

  @Test
  @Order(4)
  void aPartitionedTableChangeWakesTheSubscriber() throws Exception {
    sql("DROP TABLE IF EXISTS rp_part; CREATE TABLE rp_part (id int, board_id text NOT NULL, PRIMARY KEY (id, board_id))"
        + " PARTITION BY HASH (board_id);"
        + " CREATE TABLE rp_part_0 PARTITION OF rp_part FOR VALUES WITH (MODULUS 2, REMAINDER 0);"
        + " CREATE TABLE rp_part_1 PARTITION OF rp_part FOR VALUES WITH (MODULUS 2, REMAINDER 1);"
        + " ALTER TABLE rp_part_0 REPLICA IDENTITY FULL; ALTER TABLE rp_part_1 REPLICA IDENTITY FULL");
    var seen = new CopyOnWriteArrayList<String>();
    PgInvalidationRule spy = new PgInvalidationRule() {
      @Override public String query() { return "Spy"; }
      @Override public String[] tables() { return new String[0]; }
      @Override public Set<String> affectedParams(String t, Function<String, Set<String>> v, PgPool p) {
        seen.add(t);
        return Set.of();
      }
    };
    start(direct("Part", "rp_part", "board_id"), spy);
    var a = sub("Part", "A");
    sql("INSERT INTO rp_part VALUES (1, 'A')");
    assertTrue(await(a, 1, 3000), "insert into partitioned rp_part woke nobody; WAL reported tables " + seen);
  }

  @Test
  @Order(5)
  void aParamTheQueryAcceptsIsAlsoMatchedByInvalidation() throws Exception {
    sql("DROP TABLE IF EXISTS rp_typed; CREATE TABLE rp_typed (id int PRIMARY KEY, owner uuid, flag boolean,"
        + " amount numeric(10,2), code char(5), n bigint, v int); ALTER TABLE rp_typed REPLICA IDENTITY FULL;"
        + " INSERT INTO rp_typed VALUES (1, 'aaaaaaaa-0000-0000-0000-000000000001', true, 1.5, 'EU', 7, 0)");
    Map<String, String> clientParam = Map.of(
        "owner", "AAAAAAAA-0000-0000-0000-000000000001",
        "flag", "true",
        "amount", "1.5",
        "code", "EU",
        "n", "07");
    start(clientParam.keySet().stream()
        .map(col -> direct("By_" + col, "rp_typed", col)).toArray(PgInvalidationRule[]::new));
    var control = new AtomicInteger();
    hub.subscribe("By_n", "7", control::incrementAndGet);
    var fires = new java.util.TreeMap<String, AtomicInteger>();
    try (Arena a = Arena.ofConfined()) {
      for (var e : clientParam.entrySet()) {
        List<String> rows = Pg.textColumnParam(a, admin,
            "SELECT id::text FROM rp_typed WHERE " + e.getKey() + " = $1", e.getValue()).getOrThrow();
        assertEquals(List.of("1"), rows, "control: the query matches the row for param " + e);
        fires.put(e.getKey(), sub("By_" + e.getKey(), e.getValue()));
      }
    }
    sql("UPDATE rp_typed SET v = v + 1 WHERE id = 1");
    assertTrue(await(control, 1, 5000), "control: canonical text form wakes");
    Thread.sleep(1500);
    var stale = fires.entrySet().stream().filter(e -> e.getValue().get() == 0)
        .map(e -> e.getKey() + "=" + clientParam.get(e.getKey())).toList();
    assertTrue(stale.isEmpty(), "subscribers whose query returns the row but were never woken: " + stale);
  }

  @Test
  @Order(6)
  void aJoinedTableChangeWakesTheSubscriberWhenThePoolRoleIsUnderForcedRls() throws Exception {
    sql("DROP TABLE IF EXISTS rp_widgets; DROP TABLE IF EXISTS rp_boxes;"
        + " DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'rp_app') THEN CREATE ROLE rp_app LOGIN; END IF; END $$;"
        + " CREATE TABLE rp_boxes (id int PRIMARY KEY, tenant text NOT NULL, region text NOT NULL, name text);"
        + " CREATE TABLE rp_widgets (id int PRIMARY KEY, tenant text NOT NULL, box_id int NOT NULL, name text);"
        + " ALTER TABLE rp_boxes REPLICA IDENTITY FULL; ALTER TABLE rp_widgets REPLICA IDENTITY FULL;"
        + " ALTER TABLE rp_boxes ENABLE ROW LEVEL SECURITY; ALTER TABLE rp_boxes FORCE ROW LEVEL SECURITY;"
        + " CREATE POLICY rp_boxes_tenant_isolation ON rp_boxes USING (tenant = current_setting('app.tenant', true)::text);"
        + " GRANT SELECT ON rp_boxes, rp_widgets TO rp_app;"
        + " INSERT INTO rp_boxes VALUES (1, 't1', 'EU', 'box')");
    pool.close();
    pool = new PgPool(CONNINFO.replace("user=postgres", "user=rp_app"), 2, Duration.ofSeconds(2));
    start(joined("WidgetsByRegion", "rp_boxes", "rp_widgets"));
    var eu = sub("WidgetsByRegion", "EU");
    sql("UPDATE rp_boxes SET name = 'box2' WHERE id = 1");
    assertTrue(await(eu, 1, 5000), "control: a change on the param table wakes EU");
    sql("INSERT INTO rp_widgets VALUES (1, 't1', 1, 'w')");
    assertTrue(await(eu, 2, 2500),
        "a widget was added to an EU box but the back-reference lookup (no tenant context) resolved nothing");
  }

  @Test
  @Order(7)
  void aFailedRequeryIsRetriedOrSurfaced() throws Exception {
    sql("DROP TABLE IF EXISTS rp_tasks; CREATE TABLE rp_tasks (id int PRIMARY KEY, board_id text NOT NULL, title text);"
        + " ALTER TABLE rp_tasks REPLICA IDENTITY FULL");
    start(direct("Tasks", "rp_tasks", "board_id"));
    var calls = new AtomicInteger();
    hub.subscribe("Tasks", "A", () -> {
      if (calls.incrementAndGet() == 1) throw new IllegalStateException("pool exhausted (simulated failed re-query)");
    });
    sql("INSERT INTO rp_tasks VALUES (1, 'A', 't')");
    assertTrue(await(calls, 1, 5000), "control: listener called");
    String after = one("SELECT pg_current_wal_lsn()::text");
    Thread.sleep(2500);
    String confirmed = one("SELECT (confirmed_flush_lsn >= '" + after + "'::pg_lsn)::text FROM pg_replication_slots"
        + " WHERE slot_name = '" + SLOT + "'");
    long reactive = events.stream().filter(e -> e instanceof ReactiveEvent).count();
    assertTrue(calls.get() >= 2 || reactive > 0,
        "the only re-query for this change failed; listener calls=" + calls.get() + ", reactive events=" + reactive
            + ", slot confirmed past the change=" + confirmed);
  }

  @Test
  @Order(8)
  void anErrorThrownByOneListenerDoesNotKillTheFeed() throws Exception {
    sql("DROP TABLE IF EXISTS rp_tasks; CREATE TABLE rp_tasks (id int PRIMARY KEY, board_id text NOT NULL, title text);"
        + " ALTER TABLE rp_tasks REPLICA IDENTITY FULL");
    start(direct("Tasks", "rp_tasks", "board_id"));
    var a = new AtomicInteger();
    hub.subscribe("Tasks", "A", () -> {
      a.incrementAndGet();
      throw new StackOverflowError("simulated listener Error");
    });
    var b = sub("Tasks", "B");
    sql("INSERT INTO rp_tasks VALUES (1, 'A', 't')");
    assertTrue(await(a, 1, 5000), "control: A called");
    sql("INSERT INTO rp_tasks VALUES (2, 'B', 't')");
    long reactive = events.stream().filter(e -> e instanceof ReactiveEvent).count();
    assertTrue(await(b, 1, 3000), "after one listener threw an Error, B is never woken again; reactive events="
        + reactive + ", slot active=" + one("SELECT active::text FROM pg_replication_slots WHERE slot_name='" + SLOT + "'"));
  }

  @Test
  @Order(9)
  void aFailingBackReferenceLookupDoesNotWedgeEveryOtherQuery() throws Exception {
    sql("DROP TABLE IF EXISTS rp_widgets; DROP TABLE IF EXISTS rp_boxes; DROP TABLE IF EXISTS rp_tasks;"
        + " CREATE TABLE rp_tasks (id int PRIMARY KEY, board_id text NOT NULL, title text);"
        + " CREATE TABLE rp_boxes (id int PRIMARY KEY, region text NOT NULL);"
        + " CREATE TABLE rp_widgets (id int PRIMARY KEY, box_id int NOT NULL);"
        + " ALTER TABLE rp_tasks REPLICA IDENTITY FULL; ALTER TABLE rp_boxes REPLICA IDENTITY FULL;"
        + " ALTER TABLE rp_widgets REPLICA IDENTITY FULL; INSERT INTO rp_boxes VALUES (1, 'EU')");
    start(joined("WidgetsByRegion", "rp_boxes", "rp_widgets"), direct("Tasks", "rp_tasks", "board_id"));
    var a = sub("Tasks", "A");
    sql("INSERT INTO rp_tasks VALUES (1, 'A', 't')");
    assertTrue(await(a, 1, 5000), "control: Tasks feed works");
    sql("ALTER TABLE rp_boxes RENAME TO rp_boxes_renamed");
    sql("INSERT INTO rp_widgets VALUES (1, 1)");
    sql("INSERT INTO rp_tasks VALUES (2, 'A', 't')");
    boolean woken = await(a, 2, 6000);
    long dropped = events.stream().filter(e -> e instanceof ReactiveEvent.StreamDropped).count();
    long reconnected = events.stream().filter(e -> e instanceof ReactiveEvent.StreamReconnected).count();
    assertTrue(woken, "an unrelated query's subscriber is starved: one failing lookup replays forever;"
        + " StreamDropped=" + dropped + " StreamReconnected=" + reconnected + " in 6s; last error: "
        + events.stream().filter(e -> e instanceof ReactiveEvent.StreamDropped).reduce((x, y) -> y).orElse(null));
  }

  @Test
  @Order(10)
  void aBlockedListenerDoesNotStallOtherSubscribersOrLeakTheSlotOnClose() throws Exception {
    sql("DROP TABLE IF EXISTS rp_tasks; CREATE TABLE rp_tasks (id int PRIMARY KEY, board_id text NOT NULL, title text);"
        + " ALTER TABLE rp_tasks REPLICA IDENTITY FULL");
    start(direct("Tasks", "rp_tasks", "board_id"));
    var release = new CountDownLatch(1);
    var entered = new AtomicInteger();
    hub.subscribe("Tasks", "SLOW", () -> {
      entered.incrementAndGet();
      boolean interrupted = false;
      while (release.getCount() > 0) {
        try {
          release.await();
        } catch (InterruptedException e) {
          interrupted = true;
        }
      }
      if (interrupted) Thread.currentThread().interrupt();
    });
    var b = sub("Tasks", "B");
    try {
      sql("INSERT INTO rp_tasks VALUES (1, 'SLOW', 't')");
      assertTrue(await(entered, 1, 5000), "control: slow client's send is blocked");
      sql("INSERT INTO rp_tasks VALUES (2, 'B', 't')");
      boolean bWoken = await(b, 1, 3000);
      long t0 = System.nanoTime();
      invalidator.close();
      invalidator = null;
      long closeMs = (System.nanoTime() - t0) / 1_000_000;
      String slots = one("SELECT count(*)::text FROM pg_replication_slots WHERE slot_name = '" + SLOT + "'");
      assertTrue(bWoken && slots.equals("0"), "B woken while another subscriber blocks=" + bWoken
          + "; close() took " + closeMs + " ms; slots left behind after close()=" + slots);
    } finally {
      release.countDown();
      Thread.sleep(500);
      Wal.drop(admin, SLOT);
    }
  }

  @Test
  @Order(11)
  void unsubscribedParamsDoNotAccumulate() throws Exception {
    ReactiveHub h = new ReactiveHub(null, List.of());
    for (int i = 0; i < 10_000; i++) h.unsubscribe(h.subscribe("Q", "param-" + i, () -> { }));
    Field f = ReactiveHub.class.getDeclaredField("buckets");
    f.setAccessible(true);
    Map<?, ?> byParam = (Map<?, ?>) ((Map<?, ?>) f.get(h)).get("Q");
    assertEquals(0, byParam.size(), "empty buckets retained after every subscriber left");
  }

  @Test
  @Order(12)
  void slotMonitorKeepsPollingAfterOneFailedLease() throws Exception {
    sql("SELECT pg_create_logical_replication_slot('rv_monitor', 'pgoutput')");
    var failFirst = new AtomicBoolean(true);
    ConnectionSource flaky = new ConnectionSource() {
      @Override public Result<MemorySegment> lease() {
        return failFirst.getAndSet(false) ? Result.failure("pool exhausted") : pool.lease();
      }
      @Override public void release(MemorySegment conn) { pool.release(conn); }
      @Override public void close() { }
    };
    try (SlotMonitor ignored = SlotMonitor.start(flaky, "rv_monitor", Duration.ofMillis(50))) {
      Thread.sleep(1500);
    } finally {
      sql("SELECT pg_drop_replication_slot('rv_monitor')");
    }
    long checks = events.stream().filter(e -> e instanceof ReactiveEvent.SlotHealthChecked).count();
    assertTrue(checks > 0, "one transient lease failure silently ended monitoring; health events in 1.5s=" + checks);
  }

  @Test
  @Order(13)
  void aSecondInvalidatorOnTheSameSlotWhileTheFirstReconnectsDoesNotSilenceTheFirst() throws Exception {
    sql("DROP TABLE IF EXISTS rp_tasks; CREATE TABLE rp_tasks (id int PRIMARY KEY, board_id text NOT NULL, title text);"
        + " ALTER TABLE rp_tasks REPLICA IDENTITY FULL");
    start(direct("Tasks", "rp_tasks", "board_id"));
    var a = sub("Tasks", "A");
    sql("INSERT INTO rp_tasks VALUES (1, 'A', 't')");
    assertTrue(await(a, 1, 5000), "control");
    ReactiveHub hub2 = new ReactiveHub(pool, List.of(direct("Tasks", "rp_tasks", "board_id")));
    Invalidator second = null;
    String firstAttempt = "constructed";
    try {
      try {
        second = new Invalidator(CONNINFO, hub2, SLOT);
      } catch (RuntimeException e) {
        firstAttempt = "threw: " + e.getMessage();
      }
      for (int i = 0; i < 200 && second == null; i++) {
        sql("SELECT pg_terminate_backend(active_pid) FROM pg_replication_slots WHERE slot_name = '" + SLOT
            + "' AND active_pid IS NOT NULL");
        try {
          second = new Invalidator(CONNINFO, hub2, SLOT);
        } catch (RuntimeException e) {
          Thread.sleep(5);
        }
      }
      assertTrue(second != null, "could not take the slot over in 200 tries (no repro)");
      int before = a.get();
      sql("INSERT INTO rp_tasks VALUES (2, 'A', 't')");
      boolean woken = await(a, before + 1, 6000);
      assertTrue(woken, "second instance with the same slot name (first attempt while active " + firstAttempt
          + ") took the slot during a reconnect; the first instance's subscriber is never woken again; events="
          + events.stream().filter(e -> e instanceof ReactiveEvent).map(e -> e.getClass().getSimpleName())
              .distinct().toList());
    } finally {
      if (second != null) {
        invalidator.close();
        invalidator = second;
      }
    }
  }

  @Test
  @Order(14)
  void aRequeryTriggeredByACommitSeesThatCommit() throws Exception {
    sql("DROP TABLE IF EXISTS rp_sync; CREATE TABLE rp_sync (id int PRIMARY KEY, board_id text NOT NULL);"
        + " ALTER TABLE rp_sync REPLICA IDENTITY FULL");
    start(direct("Sync", "rp_sync", "board_id"));
    var seenCounts = new CopyOnWriteArrayList<String>();
    var fires = new AtomicInteger();
    hub.subscribe("Sync", "A", () -> {
      MemorySegment c = pool.lease().getOrThrow();
      try (Arena a = Arena.ofConfined()) {
        seenCounts.add(Pg.textColumn(a, c, "SELECT count(*)::text FROM rp_sync WHERE board_id = 'A'").getOrThrow().get(0));
      } finally {
        pool.release(c);
      }
      fires.incrementAndGet();
    });
    MemorySegment writer = Pg.connect(ARENA, CONNINFO).getOrThrow();
    sql("ALTER SYSTEM SET synchronous_standby_names = 'ghost'");
    sql("SELECT pg_reload_conf()");
    Thread.sleep(500);
    Thread t = Thread.ofPlatform().start(() -> {
      try (Arena a = Arena.ofConfined()) {
        Pg.exec(a, writer, "INSERT INTO rp_sync VALUES (1, 'A')");
      }
    });
    try {
      boolean fired = await(fires, 1, 5000);
      sql("ALTER SYSTEM RESET synchronous_standby_names");
      sql("SELECT pg_reload_conf()");
      t.join(10_000);
      Thread.sleep(2500);
      String actual = one("SELECT count(*)::text FROM rp_sync WHERE board_id = 'A'");
      assertTrue(fired, "no invalidation before the commit became visible (race not reproduced)");
      assertEquals(actual, seenCounts.get(seenCounts.size() - 1),
          "the subscriber's last pushed result is older than the database; re-query results=" + seenCounts
              + ", rows now=" + actual);
    } finally {
      sql("ALTER SYSTEM RESET synchronous_standby_names");
      sql("SELECT pg_reload_conf()");
      t.join(10_000);
      Pg.finish(writer);
    }
  }
}
