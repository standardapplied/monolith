package monolith.pg.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import monolith.pg.runtime.MonolithEvent;
import monolith.pg.runtime.Observability;
import monolith.pg.runtime.Pg;
import monolith.pg.runtime.PgParam;
import monolith.pg.runtime.PgPool;
import monolith.pg.runtime.Result;
import monolith.pg.runtime.Tx;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Review repros: each test PASSES when the defect is present. Evidence lines start with EVIDENCE. */
class ReviewReproIT {

  private static final String CONNINFO = System.getenv("MONOLITH_TEST_CONNINFO");
  private static final Backoff BACKOFF = Backoff.fixed(Duration.ofMillis(50));
  private static PgPool pool;

  @BeforeAll
  static void connect() {
    pool = new PgPool(CONNINFO, 12);
  }

  @AfterAll
  static void close() {
    pool.close();
  }

  @BeforeEach
  void freshSchema() {
    onConn(c -> {
      exec(c, "DROP TABLE IF EXISTS monolith_queue, side_effect");
      Queue.install(c).getOrThrow();
      exec(c, "CREATE TABLE side_effect (id bigint)");
      return null;
    });
  }

  @AfterEach
  void resetObserver() {
    Observability.reset();
  }

  @Test
  void staleWorkerSettlesAfterReclaim() throws Exception {
    var events = Collections.synchronizedList(new ArrayList<MonolithEvent>());
    Observability.use(events::add);
    long m1 = enqueue("t", "k", "m1", 5);
    long m2 = enqueue("t", "k", "m2", 5);
    DeliveredMessage a = claimOne(Duration.ofSeconds(1));
    assertEquals(m1, a.id());

    Thread workerA = Thread.ofPlatform().start(() ->
        Delivery.process(pool, a, (c, m) -> {
          sleep(2500);
          return Result.success(null);
        }, false, BACKOFF));

    sleep(1500);
    DeliveredMessage b = claimOne(Duration.ofSeconds(30));
    say("worker B reclaimed id=" + b.id() + " attempt=" + b.attempt() + " while worker A still runs it");
    assertEquals(m1, b.id());
    var bStarted = new CountDownLatch(1);
    var bFinish = new CountDownLatch(1);
    Thread workerB = Thread.ofPlatform().start(() ->
        Delivery.process(pool, b, (c, m) -> {
          bStarted.countDown();
          await(bFinish);
          return Result.failure("B fails");
        }, false, BACKOFF));
    bStarted.await();
    workerA.join();

    say("after stale A settles: m1 status=" + status(m1) + " while B's handler for m1 is still running");
    assertEquals("succeeded", status(m1));
    List<DeliveredMessage> next = onConn(c -> Queue.claim(c, "t", 5, Duration.ofSeconds(30)).getOrThrow());
    say("claim while B still runs m1 returned ids=" + next.stream().map(DeliveredMessage::id).toList()
        + " (m2=" + m2 + "): two messages of key k in flight at once");
    assertEquals(m2, next.get(0).id());

    bFinish.countDown();
    workerB.join();
    say("after B's failure settles: m1 status=" + status(m1)
        + " (a succeeded message is pending again, behind m2 which is in flight)");
    assertEquals("pending", status(m1));
    say("events for m1: " + events.stream().filter(e -> e instanceof QueueEvent q
        && !(q instanceof QueueEvent.Enqueued)).toList());
  }

  @Test
  void transactionalAckAppliesTheWriteTwice() throws Exception {
    long id = enqueue("t", null, "m", 5);
    DeliveredMessage a = claimOne(Duration.ofSeconds(1));
    Thread workerA = Thread.ofPlatform().start(() ->
        Delivery.process(pool, a, (c, m) -> {
          insertSideEffect(c, m.id()).getOrThrow();
          sleep(2500);
          return Result.success(null);
        }, true, BACKOFF));
    sleep(1500);
    DeliveredMessage b = claimOne(Duration.ofSeconds(30));
    assertEquals(id, b.id());
    var outcomeB = Delivery.process(pool, b, (c, m) -> insertSideEffect(c, m.id()), true, BACKOFF);
    workerA.join();
    int effects = count("SELECT count(*) FROM side_effect WHERE id = " + id);
    say("transactional ack: B outcome=" + outcomeB + ", status=" + status(id)
        + ", side_effect rows for the one message=" + effects);
    assertEquals(2, effects);
  }

  @Test
  void subSecondLeaseDeliversTheSameMessageConcurrently() {
    enqueue("t", null, "m", 25);
    var invocations = new AtomicInteger();
    var concurrent = new AtomicInteger();
    var maxConcurrent = new AtomicInteger();
    try (Worker ignored = Queue.worker(pool, "t").withConcurrency(4)
        .withPollInterval(Duration.ofMillis(50)).withLease(Duration.ofMillis(900))
        .onMessage((c, m) -> {
          invocations.incrementAndGet();
          maxConcurrent.accumulateAndGet(concurrent.incrementAndGet(), Math::max);
          sleep(400);
          concurrent.decrementAndGet();
          return Result.success(null);
        }).start()) {
      sleep(1500);
    }
    say("lease=900ms, one message: handler invocations=" + invocations.get()
        + ", max concurrent=" + maxConcurrent.get() + ", attempts=" + count("SELECT attempts FROM monolith_queue"));
    assertTrue(invocations.get() > 1);
  }

  @Test
  void heartbeatDiesSilentlyAfterOneFailure() {
    long m1 = enqueue("t", "k", "m1", 5);
    long m2 = enqueue("t", "k", "m2", 5);
    var m2Running = new CountDownLatch(1);
    try (PgPool tiny = new PgPool(CONNINFO, 1, Duration.ofMillis(200));
        Worker ignored = Queue.worker(tiny, "t").withConcurrency(1)
            .withPollInterval(Duration.ofMillis(50)).withLease(Duration.ofSeconds(2))
            .onMessage((c, m) -> {
              if (m.id() == m1) {
                sleep(1500);
              } else {
                m2Running.countDown();
                sleep(5000);
              }
              return Result.success(null);
            }).start()) {
      await(m2Running);
      sleep(3000);
      String expired = text("SELECT lease_until < now() FROM monolith_queue WHERE id = " + m2);
      List<DeliveredMessage> stolen = onConn(c -> Queue.claim(c, "t", 5, Duration.ofSeconds(30)).getOrThrow());
      say("3s into m2's handler (lease 2s, heartbeat every 666ms): lease expired=" + expired
          + ", a second claimer got ids=" + stolen.stream().map(DeliveredMessage::id).toList()
          + " attempt=" + (stolen.isEmpty() ? "-" : stolen.get(0).attempt()));
      assertEquals("t", expired);
      assertEquals(m2, stolen.get(0).id());
    }
  }

  @Test
  void controlLoopDiesOnOnePoolTimeout() {
    try (PgPool tiny = new PgPool(CONNINFO, 1, Duration.ofMillis(200))) {
      Worker worker = Queue.worker(tiny, "t").withPollInterval(Duration.ofMillis(50))
          .withLease(Duration.ofSeconds(30)).onMessage((c, m) -> Result.success(null)).start();
      MemorySegment held = tiny.lease().getOrThrow();
      sleep(700);
      tiny.release(held);
      enqueue("t", null, "m", 5);
      sleep(3000);
      say("pool was busy for 700ms (lease timeout 200ms); 3s after it freed: status="
          + text("SELECT status || ' attempts=' || attempts FROM monolith_queue"));
      assertEquals(0, count("SELECT count(*) FROM monolith_queue WHERE status = 'succeeded'"));
      worker.close();
    }
  }

  @Test
  void listenerLossKillsTheWorker() {
    Worker worker = Queue.worker(pool, "t").withPollInterval(Duration.ofMillis(50))
        .withLease(Duration.ofSeconds(30)).onMessage((c, m) -> Result.success(null)).start();
    sleep(300);
    String killed = text("SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity "
        + "WHERE query LIKE 'LISTEN%' AND pid <> pg_backend_pid()");
    sleep(300);
    enqueue("t", null, "m", 5);
    sleep(3000);
    say("terminated " + killed + " LISTEN backend; 3s after an enqueue: status="
        + text("SELECT status || ' attempts=' || attempts FROM monolith_queue"));
    assertEquals(0, count("SELECT count(*) FROM monolith_queue WHERE status = 'succeeded'"));
    worker.close();
  }

  @Test
  void idleWorkersPinEveryCarrier() throws Exception {
    int cores = Runtime.getRuntime().availableProcessors();
    List<Worker> workers = new ArrayList<>();
    for (int i = 0; i < cores; i++) {
      workers.add(Queue.worker(pool, "p" + i).withPollInterval(Duration.ofSeconds(4))
          .withLease(Duration.ofSeconds(30)).onMessage((c, m) -> Result.success(null)).start());
    }
    sleep(500);
    long t0 = System.nanoTime();
    var ran = new CountDownLatch(1);
    Thread.ofVirtual().start(ran::countDown);
    boolean started = ran.await(3, TimeUnit.SECONDS);
    say(cores + " idle workers on " + cores + " cores: an unrelated virtual thread "
        + (started ? "started after " + millisSince(t0) + "ms" : "did not start within 3000ms"));

    long id = enqueue("p0", null, "m", 5);
    long t1 = System.nanoTime();
    while (!"succeeded".equals(status(id)) && millisSince(t1) < 12000) {
      sleep(25);
    }
    say("message enqueued to p0 with " + cores + " idle workers: status=" + status(id)
        + " after " + millisSince(t1) + "ms (poll interval 4000ms)");
    Thread closer = Thread.ofPlatform().start(() -> workers.forEach(Worker::close));
    closer.join();
    assertTrue(!started || millisSince(t0) > 1000);
  }

  @Test
  void aKeyDrainsOneMessagePerPollInterval() {
    for (int i = 0; i < 6; i++) {
      enqueue("t", "k", "m" + i, 5);
    }
    long t0 = System.nanoTime();
    try (Worker ignored = Queue.worker(pool, "t").withPollInterval(Duration.ofSeconds(1))
        .withLease(Duration.ofSeconds(30)).onMessage((c, m) -> Result.success(null)).start()) {
      while (count("SELECT count(*) FROM monolith_queue WHERE status = 'succeeded'") < 6
          && millisSince(t0) < 20000) {
        sleep(25);
      }
    }
    say("6 same-key messages, no-op handler, default 1s poll: drained in " + millisSince(t0) + "ms");
    assertTrue(millisSince(t0) > 4000);
  }

  @Test
  void anErrorFromTheHandlerNeverDeadLetters() {
    long id = enqueue("t", null, "m", 2);
    var invocations = new AtomicInteger();
    try (Worker ignored = Queue.worker(pool, "t").withPollInterval(Duration.ofMillis(50))
        .withLease(Duration.ofSeconds(1)).withBackoff(BACKOFF)
        .onMessage((c, m) -> {
          invocations.incrementAndGet();
          throw new AssertionError("handler bug");
        }).start()) {
      sleep(6500);
    }
    say("handler throws an Error, maxAttempts=2: after 6.5s invocations=" + invocations.get() + ", row="
        + text("SELECT status || ' attempts=' || attempts || ' last_error=' || coalesce(last_error, 'NULL')"
            + " FROM monolith_queue WHERE id = " + id));
    assertEquals("pending", status(id));
    assertTrue(invocations.get() > 2);
  }

  @Test
  void aCrashingMessageExceedsItsAttemptBudget() {
    long id = enqueue("t", "k", "poison", 2);
    long successor = enqueue("t", "k", "next", 2);
    int last = 0;
    for (int i = 0; i < 4; i++) {
      last = claimOne(Duration.ofSeconds(1)).attempt();
      sleep(1100);
    }
    say("maxAttempts=2, worker crashes on every claim: 4th claim delivered attempt=" + last + ", status="
        + status(id) + ", successor " + successor + " status=" + status(successor) + " attempts="
        + text("SELECT attempts FROM monolith_queue WHERE id = " + successor));
    assertEquals(4, last);
  }

  @Test
  void aNulInTheErrorLoopsForever() {
    long id = enqueue("t", null, "m", 1);
    DeliveredMessage m = claimOne(Duration.ofSeconds(1));
    String thrown;
    try {
      thrown = "no exception, outcome=" + Delivery.process(pool, m, (c, x) -> Result.failure("bad\u0000byte"),
          false, BACKOFF);
    } catch (RuntimeException e) {
      thrown = e.toString().lines().findFirst().orElse("");
    }
    say("failure text with a NUL, maxAttempts=1: " + thrown + " ; status=" + status(id));
  }

  @Test
  void replayRunsBesideALaterMessageOfTheKey() {
    long m1 = enqueue("t", "k", "m1", 5);
    long m2 = enqueue("t", "k", "m2", 5);
    long m3 = enqueue("t", "k", "m3", 5);
    onConn(c -> Queue.markDead(c, claimOne(Duration.ofSeconds(30)).id(), "dead").getOrThrow());
    long inFlight = claimOne(Duration.ofSeconds(30)).id();
    onConn(c -> Queue.replay(c, m1).getOrThrow());
    List<DeliveredMessage> next = onConn(c -> Queue.claim(c, "t", 5, Duration.ofSeconds(30)).getOrThrow());
    say("m1 dead, m2 in flight (id " + inFlight + "), replay(m1): next claim returned ids="
        + next.stream().map(DeliveredMessage::id).toList() + " (m1=" + m1 + ", m2=" + m2 + ", m3=" + m3 + ")");
    assertEquals(m2, inFlight);
    assertEquals(m1, next.get(0).id());
    say("replay of a missing id returns " + onConn(c -> Queue.replay(c, 999_999L)));
  }

  @Test
  void outOfOrderCommitRunsTheKeyConcurrently() {
    MemorySegment slow = pool.lease().getOrThrow();
    exec(slow, "BEGIN");
    long first = Queue.enqueue(slow, message("t", "k", "first", null, 5)).getOrThrow();
    long second = enqueue("t", "k", "second", 5);
    long claimedEarly = claimOne(Duration.ofSeconds(30)).id();
    exec(slow, "COMMIT");
    pool.release(slow);
    List<DeliveredMessage> next = onConn(c -> Queue.claim(c, "t", 5, Duration.ofSeconds(30)).getOrThrow());
    say("id " + first + " committed after id " + second + ": claimed " + claimedEarly + " first, then "
        + next.stream().map(DeliveredMessage::id).toList() + " while it was still in flight");
    assertEquals(second, claimedEarly);
    assertEquals(first, next.get(0).id());
  }

  @Test
  void enqueuedEventIsEmittedForARolledBackEnqueue() {
    var events = Collections.synchronizedList(new ArrayList<MonolithEvent>());
    Observability.use(events::add);
    onConn(c -> Tx.tx(c, x -> {
      Queue.enqueue(x, message("t", null, "m", null, 5)).getOrThrow();
      return Result.<Void>failure("rollback");
    }));
    long enqueuedEvents = events.stream().filter(QueueEvent.Enqueued.class::isInstance).count();
    say("rolled-back enqueue: rows=" + count("SELECT count(*) FROM monolith_queue")
        + ", Enqueued events=" + enqueuedEvents);
    assertEquals(1, enqueuedEvents);
  }

  @Test
  void idempotencyKeyIsForgottenByPurge() {
    long first = onConn(c -> Queue.enqueue(c, message("t", null, "m", "req-1", 5)).getOrThrow());
    onConn(c -> Queue.markSucceeded(c, claimOne(Duration.ofSeconds(30)).id()).getOrThrow());
    onConn(c -> Queue.purgeSucceeded(c, "t", Duration.ZERO).getOrThrow());
    long second = onConn(c -> Queue.enqueue(c, message("t", null, "m", "req-1", 5)).getOrThrow());
    say("same idempotency key after purge: first id=" + first + ", second id=" + second + ", pending rows="
        + count("SELECT count(*) FROM monolith_queue WHERE status = 'pending'"));
    assertTrue(second != first);
  }

  @Test
  void idempotentEnqueueUnderConcurrencyAndIsolation() throws Exception {
    MemorySegment a = pool.lease().getOrThrow();
    exec(a, "BEGIN");
    long first = Queue.enqueue(a, message("t", null, "m", "req-1", 5)).getOrThrow();
    long t0 = System.nanoTime();
    var result = new java.util.concurrent.atomic.AtomicReference<String>();
    Thread b = Thread.ofPlatform().start(() -> result.set(describe(() ->
        onConn(c -> Queue.enqueue(c, message("t", null, "m", "req-1", 5))))));
    sleep(1000);
    say("second enqueue of the same key while the first is uncommitted: finished after 1s=" + (result.get() != null));
    exec(a, "COMMIT");
    b.join();
    say("after the first commits: " + result.get() + " (first id=" + first + ", waited " + millisSince(t0) + "ms)");

    exec(a, "BEGIN ISOLATION LEVEL REPEATABLE READ");
    text(a, "SELECT count(*) FROM monolith_queue");
    onConn(c -> Queue.enqueue(c, message("t", null, "m", "req-2", 5)).getOrThrow());
    say("REPEATABLE READ, key committed by another session after our snapshot: "
        + describe(() -> Queue.enqueue(a, message("t", null, "m", "req-2", 5))));
    exec(a, "ROLLBACK");
    pool.release(a);
  }

  @Test
  void aHandlerThatLeavesATransactionOpenLosesTheAck() {
    var events = Collections.synchronizedList(new ArrayList<MonolithEvent>());
    Observability.use(events::add);
    long id = enqueue("t", null, "m", 5);
    DeliveredMessage m = claimOne(Duration.ofSeconds(30));
    var outcome = Delivery.process(pool, m, (c, x) -> {
      exec(c, "BEGIN");
      return insertSideEffect(c, x.id());
    }, false, BACKOFF);
    say("handler left a transaction open: outcome=" + outcome + ", Succeeded events="
        + events.stream().filter(QueueEvent.Succeeded.class::isInstance).count() + ", status=" + status(id)
        + ", side effects=" + count("SELECT count(*) FROM side_effect"));
    assertEquals("pending", status(id));
  }

  @Test
  void emptyPayloadAndLargePayload() {
    say("empty payload: " + describe(() -> onConn(c ->
        Queue.enqueue(c, Message.builder().withTopic("t").withPayload(new byte[0]).build()))));
    List<DeliveredMessage> got = onConn(c -> Queue.claim(c, "t", 5, Duration.ofSeconds(30)).getOrThrow());
    say("claimed " + got.size() + (got.isEmpty() ? "" : " payload length=" + got.get(0).payload().length));
    byte[] big = new byte[64 * 1024 * 1024];
    long t0 = System.nanoTime();
    say("64 MiB payload: " + describe(() -> onConn(c ->
        Queue.enqueue(c, Message.builder().withTopic("big").withPayload(big).build())))
        + " in " + millisSince(t0) + "ms");
    long t1 = System.nanoTime();
    List<DeliveredMessage> bigGot = onConn(c -> Queue.claim(c, "big", 5, Duration.ofSeconds(30)).getOrThrow());
    say("claimed " + bigGot.size() + " payload length="
        + (bigGot.isEmpty() ? -1 : bigGot.get(0).payload().length) + " in " + millisSince(t1) + "ms");
  }

  @Test
  void heartbeatRelatedUpdatesAreNeverHot() {
    long id = enqueue("t", null, "m", 5);
    DeliveredMessage m = claimOne(Duration.ofSeconds(30));
    for (int i = 0; i < 20; i++) {
      onConn(c -> Queue.extendLease(c, new long[] {id}, Duration.ofSeconds(30)).getOrThrow());
    }
    onConn(c -> Queue.markSucceeded(c, m.id()).getOrThrow());
    sleep(1500);
    say("1 claim + 20 heartbeats + 1 ack: " + text("SELECT 'n_tup_upd=' || n_tup_upd || ' n_tup_hot_upd=' || "
        + "n_tup_hot_upd FROM pg_stat_user_tables WHERE relname = 'monolith_queue'"));
  }

  private static String describe(java.util.function.Supplier<Result<Long>> call) {
    try {
      Result<Long> r = call.get();
      return r instanceof Result.Failure<Long> f
          ? "Failure(" + f.error().lines().findFirst().orElse("") + ")"
          : "Success(" + r.getOrThrow() + ")";
    } catch (RuntimeException e) {
      return "THROWN " + e.toString().lines().findFirst().orElse("");
    }
  }

  private static void say(String line) {
    System.out.println("EVIDENCE " + line);
  }

  private static long millisSince(long t0) {
    return Duration.ofNanos(System.nanoTime() - t0).toMillis();
  }

  private static Message message(String topic, String key, String payload, String idem, int maxAttempts) {
    return Message.builder().withTopic(topic).withKey(key).withIdempotencyKey(idem)
        .withPayload(payload.getBytes(StandardCharsets.UTF_8)).withMaxAttempts(maxAttempts).build();
  }

  private static long enqueue(String topic, String key, String payload, int maxAttempts) {
    return onConn(c -> Queue.enqueue(c, message(topic, key, payload, null, maxAttempts)).getOrThrow());
  }

  private static DeliveredMessage claimOne(Duration lease) {
    return onConn(c -> Queue.claim(c, "t", 1, lease).getOrThrow().get(0));
  }

  private static Result<Void> insertSideEffect(MemorySegment conn, long id) {
    try (Arena a = Arena.ofConfined()) {
      var p = PgParam.bind(a, id);
      return Pg.execParamsBinary(a, conn, "INSERT INTO side_effect (id) VALUES ($1)",
          p.values(), p.lengths(), p.formats()).map(res -> {
            Pg.clear(res);
            return null;
          });
    }
  }

  private static String status(long id) {
    return text("SELECT status FROM monolith_queue WHERE id = " + id);
  }

  private static int count(String sql) {
    return Integer.parseInt(text(sql));
  }

  private static String text(String sql) {
    return onConn(c -> text(c, sql));
  }

  private static String text(MemorySegment c, String sql) {
    try (Arena a = Arena.ofConfined()) {
      return Pg.textColumn(a, c, sql).getOrThrow().get(0);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static <T> T onConn(Function<MemorySegment, T> work) {
    MemorySegment c = pool.lease().getOrThrow();
    try {
      return work.apply(c);
    } finally {
      pool.release(c);
    }
  }

  private static void exec(MemorySegment conn, String sql) {
    try (Arena a = Arena.ofConfined()) {
      Pg.exec(a, conn, sql).getOrThrow();
    }
  }
}
