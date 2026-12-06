package spike;

import static spike.Param.OID_INT4;
import static spike.Param.OID_TEXT;
import static spike.Param.int4;
import static spike.Param.text;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import spike.Result.Err;
import spike.Result.Ok;
import spike.Workloads.Head;
import spike.Workloads.World;

final class Check {

  private record Entry(long seq, byte[] previousHash, byte[] entryHash, byte[] payload) {}

  private record Patient(UUID id, String tenant, byte[] ssn) {}

  private static final Statement ALL_WORLDS = Statement.of("SELECT id, randomnumber FROM world ORDER BY id");
  private static final Statement UNKNOWN_COLUMN = Statement.of("SELECT nope FROM world");
  private static final Statement DIVIDE = Statement.of("SELECT 1 / $1::int4", OID_INT4);
  private static final Statement CURRENT_TENANT = Statement.of("SELECT coalesce(current_setting('app.tenant', true), '')");
  private static final Statement HEAD = Statement.of("SELECT seq, hash FROM ledger_head WHERE tenant = $1", OID_TEXT);
  private static final Statement ENTRIES =
      Statement.of("SELECT seq, prev_hash, entry_hash, payload FROM ledger WHERE tenant = $1 ORDER BY seq", OID_TEXT);
  private static final Statement PATIENTS = Statement.of("SELECT id, tenant, ssn FROM patient ORDER BY id LIMIT 200");
  private static final Statement ECHO = Statement.of("SELECT $1", Param.OID_BYTEA);
  private static final int LOAD_TASKS = 64;
  private static final int LOAD_REQUESTS = 10;

  private final Pool pool;
  private final boolean batched;
  private final List<String> failures = new ArrayList<>();

  private Check(Pool pool, boolean batched) {
    this.pool = pool;
    this.batched = batched;
  }

  static List<String> run(Pool pool, boolean batched) throws InterruptedException {
    Check check = new Check(pool, batched);
    check.worlds();
    check.errors();
    check.largePipeline();
    check.tenantScope();
    long appended = check.regulatedLoad();
    check.ledgers(appended);
    check.encryption();
    return check.failures;
  }

  private void worlds() {
    int[] stored =
        expect(
            "read all worlds",
            pool.query(
                ALL_WORLDS,
                rows -> {
                  int[] numbers = new int[rows.count() + 1];
                  for (int row = 0; row < rows.count(); row++) {
                    numbers[rows.int4(row, 0)] = rows.int4(row, 1);
                  }
                  return numbers;
                }));
    if (stored == null || stored.length != Workloads.WORLD_ROWS + 1) {
      failures.add("world does not hold " + Workloads.WORLD_ROWS + " rows");
      return;
    }
    SplittableRandom random = new SplittableRandom(7);
    for (int i = 0; i < 500; i++) {
      int id = 1 + random.nextInt(Workloads.WORLD_ROWS);
      World world = expect("point", Workloads.point(pool, id));
      require(world != null && world.id() == id && world.randomNumber() == stored[id], "point returned a wrong row for id " + id);
    }
    for (int i = 0; i < 25; i++) {
      int[] ids = random.ints(20, 1, Workloads.WORLD_ROWS + 1).toArray();
      World[] worlds = expect("multi20", Workloads.multi(pool, ids));
      for (int j = 0; worlds != null && j < ids.length; j++) {
        require(
            worlds[j].id() == ids[j] && worlds[j].randomNumber() == stored[ids[j]],
            "multi20 returned a wrong row for id " + ids[j]);
      }
    }
    int id = 1 + random.nextInt(Workloads.WORLD_ROWS);
    int updated = stored[id] % Workloads.WORLD_ROWS + 1;
    World before = expect("update", Workloads.update(pool, id, updated));
    World after = expect("point after update", Workloads.point(pool, id));
    require(before != null && before.randomNumber() == stored[id], "update did not read the stored value");
    require(after != null && after.randomNumber() == updated, "update did not store the new value");
  }

  private void errors() {
    requireState("unknown column", pool.query(UNKNOWN_COLUMN, rows -> null), "42703");
    Query<World> first = Query.of(Workloads.POINT, Workloads.WORLD, int4(1));
    Query<Void> failing = Query.exec(DIVIDE, int4(0));
    Query<World> skipped = Query.of(Workloads.POINT, Workloads.WORLD, int4(2));
    requireState("error inside a pipeline", pool.run(first, failing, skipped), "22012");
    require(skipped.value() == null, "a query after a pipeline error produced a value");
    requireState("mapper failure", pool.query(Workloads.POINT, Workloads.WORLD, int4(0)), "MAPPER");

    String tenant = Workloads.tenant(63);
    UUID id = UUID.randomUUID();
    byte[] payload = id.toString().getBytes(StandardCharsets.UTF_8);
    Long seq = expect("first insert of a patient", Workloads.regulated(pool, tenant, id, payload, batched));
    requireState("duplicate patient", Workloads.regulated(pool, tenant, id, payload, batched), "23505");
    Head head = expect("head after a rolled back append", pool.query(HEAD, Workloads.HEAD, text(tenant)));
    require(seq != null && head != null && head.seq() == seq, "a failed transaction advanced the ledger head");
    Result<Void> ignored =
        pool.transaction(
            tenant,
            tx -> {
              tx.run(Query.exec(DIVIDE, int4(0)));
              return Result.ok(null);
            });
    requireState("commit after an ignored statement error", ignored, "22012");
    for (int i = 0; i < 64; i++) {
      expect("point after errors", Workloads.point(pool, 1 + i));
    }
  }

  private void largePipeline() {
    byte[] payload = new byte[16 * 1024];
    new SplittableRandom(11).nextBytes(payload);
    @SuppressWarnings("unchecked")
    Query<Boolean>[] queries = new Query[1000];
    for (int i = 0; i < queries.length; i++) {
      queries[i] = Query.of(ECHO, rows -> Arrays.equals(rows.bytes(0, 0), payload), Param.bytea(payload));
    }
    expect("pipeline larger than the socket buffers", pool.run(queries));
    for (Query<Boolean> query : queries) {
      require(Boolean.TRUE.equals(query.value()), "large pipeline returned a wrong value");
    }
  }

  private void tenantScope() {
    String tenant = Workloads.tenant(7);
    String inside = expect("tenant inside", pool.transaction(tenant, tx -> tx.query(CURRENT_TENANT, rows -> rows.text(0, 0))));
    require(tenant.equals(inside), "transaction did not see its tenant, saw '" + inside + "'");
    for (int i = 0; i < 64; i++) {
      String outside = expect("tenant outside", pool.query(CURRENT_TENANT, rows -> rows.text(0, 0)));
      require("".equals(outside), "tenant leaked out of its transaction: '" + outside + "'");
    }
  }

  private long regulatedLoad() throws InterruptedException {
    Queue<String> errors = new ConcurrentLinkedQueue<>();
    List<Thread> tasks = new ArrayList<>();
    for (int task = 0; task < LOAD_TASKS; task++) {
      SplittableRandom random = new SplittableRandom(task);
      tasks.add(
          Thread.startVirtualThread(
              () -> {
                for (int i = 0; i < LOAD_REQUESTS; i++) {
                  byte[] payload = new byte[32];
                  random.nextBytes(payload);
                  String tenant = Workloads.tenant(random.nextInt(Workloads.TENANTS));
                  if (Workloads.regulated(pool, tenant, UUID.randomUUID(), payload, batched) instanceof Err<Long> err) {
                    errors.add(err.error().toString());
                  }
                }
              }));
    }
    for (Thread task : tasks) {
      task.join();
    }
    require(errors.isEmpty(), "regulated load had " + errors.size() + " errors, first: " + errors.peek());
    return (long) LOAD_TASKS * LOAD_REQUESTS;
  }

  private void ledgers(long appended) {
    long total = 0;
    for (int index = 0; index < Workloads.TENANTS; index++) {
      String tenant = Workloads.tenant(index);
      Head head = expect("ledger head", pool.query(HEAD, Workloads.HEAD, text(tenant)));
      List<Entry> entries =
          expect(
              "ledger entries",
              pool.query(
                  ENTRIES,
                  rows -> {
                    List<Entry> all = new ArrayList<>(rows.count());
                    for (int row = 0; row < rows.count(); row++) {
                      all.add(new Entry(rows.int8(row, 0), rows.bytes(row, 1), rows.bytes(row, 2), rows.bytes(row, 3)));
                    }
                    return all;
                  },
                  text(tenant)));
      if (head == null || entries == null) {
        continue;
      }
      byte[] previous = new byte[32];
      long seq = 0;
      for (Entry entry : entries) {
        seq++;
        require(entry.seq() == seq, tenant + " ledger has a gap at seq " + seq);
        require(Arrays.equals(entry.previousHash(), previous), tenant + " ledger prev_hash breaks at seq " + seq);
        require(
            Arrays.equals(entry.entryHash(), Crypto.ledgerHash(previous, tenant, entry.payload())),
            tenant + " ledger entry_hash does not recompute at seq " + seq);
        previous = entry.entryHash();
      }
      require(head.seq() == seq && Arrays.equals(head.hash(), previous), tenant + " ledger head does not match its last entry");
      total += seq;
    }
    require(total >= appended, "ledger holds " + total + " entries, expected at least " + appended);
  }

  private void encryption() {
    List<Patient> patients =
        expect(
            "patient sample",
            pool.query(
                PATIENTS,
                rows -> {
                  List<Patient> all = new ArrayList<>(rows.count());
                  for (int row = 0; row < rows.count(); row++) {
                    all.add(new Patient(rows.uuid(row, 0), rows.text(row, 1), rows.bytes(row, 2)));
                  }
                  return all;
                }));
    if (patients == null || patients.size() < 2) {
      failures.add("patient sample is too small to check encryption");
      return;
    }
    for (int i = 0; i < patients.size(); i++) {
      Patient patient = patients.get(i);
      UUID other = patients.get((i + 1) % patients.size()).id();
      byte[] expected = Workloads.ssnFor(patient.id()).getBytes(StandardCharsets.UTF_8);
      byte[] opened =
          Crypto.decrypt(Crypto.associatedData(patient.tenant(), "patient", "ssn", patient.id()), patient.ssn())
              .orElse(null);
      require(Arrays.equals(opened, expected), "ssn of patient " + patient.id() + " did not decrypt to its value");
      require(
          Crypto.decrypt(Crypto.associatedData(patient.tenant(), "patient", "ssn", other), patient.ssn()).isEmpty(),
          "ssn of patient " + patient.id() + " decrypted under another row id");
    }
  }

  private <T> T expect(String what, Result<T> result) {
    return switch (result) {
      case Ok<T> ok -> ok.value();
      case Err<T> err -> {
        failures.add(what + " failed: " + err.error());
        yield null;
      }
    };
  }

  private void requireState(String what, Result<?> result, String sqlState) {
    require(
        result instanceof Err<?> err && sqlState.equals(err.error().sqlState()),
        what + " should fail with " + sqlState + ", got " + result);
  }

  private void require(boolean condition, String failure) {
    if (!condition) {
      failures.add(failure);
    }
  }
}
