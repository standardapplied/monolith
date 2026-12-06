package spike.bench;

import static java.nio.charset.StandardCharsets.UTF_8;
import static spike.api.Param.bytea;
import static spike.api.Param.int4;
import static spike.api.Param.int8;
import static spike.api.Param.text;
import static spike.api.Param.uuid;

import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import spike.api.ConnInfo;
import spike.api.Database;
import spike.api.DbError;
import spike.api.Param;
import spike.api.Result;
import spike.wire.PgConnection;

/** The correctness checks of SPIKE.md plus the protocol behaviours the wire client must get right. */
final class Checks {

  private record LedgerEntry(long seq, byte[] previousHash, byte[] entryHash, byte[] payload) {}

  private record Patient(UUID id, String tenant, byte[] ssn) {}

  private record Mixed(long number, String text, byte[] bytes, UUID uuid, boolean lastIsNull) {}

  private final Database database;
  private final FieldCrypto crypto;
  private final List<String> failures = new ArrayList<>();
  private int passed;

  private Checks(Database database, FieldCrypto crypto) {
    this.database = database;
    this.crypto = crypto;
  }

  static boolean run(Database database, FieldCrypto crypto, ConnInfo info) {
    Checks checks = new Checks(database, crypto);
    int[] stored = checks.storedWorld();
    if (stored != null) {
      checks.pointAndMulti(stored);
      checks.update(stored);
      checks.errorsLeaveConnectionUsable(stored);
      checks.tenantScope();
      checks.valueRoundTrip();
      checks.regulatedRun();
      checks.ledgerVerifies();
      checks.encryptionBindsRow();
    }
    if (database.arm().equals("java-wire")) {
      checks.swallowedErrorDoesNotCommit();
      checks.wireProtocol(info);
    }
    checks.failures.forEach(failure -> System.err.println("FAIL " + failure));
    System.err.println(checks.passed + " checks passed, " + checks.failures.size() + " failed");
    return checks.failures.isEmpty();
  }

  private int[] storedWorld() {
    Result<List<Workloads.World>> all =
        database.run(
            session ->
                session.query("SELECT id, randomnumber FROM world ORDER BY id", Workloads.WORLD));
    if (!(all instanceof Result.Ok<List<Workloads.World>> ok)
        || ok.value().size() != Workloads.WORLD_ROWS) {
      failures.add("world does not hold 10,000 readable rows: " + all);
      return null;
    }
    int[] stored = new int[Workloads.WORLD_ROWS + 1];
    ok.value().forEach(world -> stored[world.id()] = world.randomNumber());
    expect("world ids are 1..10000", ok.value().getLast().id() == Workloads.WORLD_ROWS);
    return stored;
  }

  private void pointAndMulti(int[] stored) {
    SplittableRandom random = new SplittableRandom(7);
    boolean pointsMatch = true;
    for (int i = 0; i < 500; i++) {
      int id = 1 + random.nextInt(Workloads.WORLD_ROWS);
      pointsMatch &= Workloads.point(database, id).equals(Result.ok(world(id, stored)));
    }
    expect("point returns the stored values", pointsMatch);
    boolean multiMatch = true;
    for (int i = 0; i < 50; i++) {
      int[] ids = Workloads.randomIds(random);
      List<Workloads.World> expected = Arrays.stream(ids).mapToObj(id -> world(id, stored)).toList();
      multiMatch &= Workloads.multi(database, ids).equals(Result.ok(expected));
    }
    expect("multi20 returns the stored values in request order", multiMatch);
  }

  private void update(int[] stored) {
    int id = 4242;
    int newValue = stored[id] % Workloads.WORLD_ROWS + 1;
    expect("update succeeds", Workloads.update(database, id, newValue).isOk());
    stored[id] = newValue;
    expect("update is visible", Workloads.point(database, id).equals(Result.ok(world(id, stored))));
  }

  private void errorsLeaveConnectionUsable(int[] stored) {
    Result<Integer> sameSession =
        database.run(
            session -> {
              Result<Integer> failed = session.one("SELECT 1 / $1", row -> row.getInt(0), int4(0));
              expect("division by zero is an Err with SQLSTATE 22012", hasState(failed, "22012"));
              return session.one("SELECT $1 + 1", row -> row.getInt(0), int4(41));
            });
    expect("session is usable after an error", sameSession.equals(Result.ok(42)));
    Result<Long> duplicate =
        database.transaction(
            null,
            session ->
                session
                    .execute(Workloads.UPDATE_WORLD, int4(-1), int4(1))
                    .flatMap(
                        _ ->
                            session.execute(
                                "INSERT INTO world (id, randomnumber) VALUES ($1, $2)",
                                int4(1),
                                int4(1))));
    expect("duplicate key is an Err with SQLSTATE 23505", hasState(duplicate, "23505"));
    expect(
        "failed transaction rolled back",
        Workloads.point(database, 1).equals(Result.ok(world(1, stored))));
    expect("pool is usable afterwards", Workloads.point(database, 2).isOk());
  }

  private void swallowedErrorDoesNotCommit() {
    Result<Integer> swallowed =
        database.transaction(
            null,
            session -> {
              session.one("SELECT 1 / $1", row -> row.getInt(0), int4(0));
              return Result.ok(1);
            });
    expect("commit of a failed transaction is reported as an Err", !swallowed.isOk());
  }

  private void tenantScope() {
    String sql = "SELECT coalesce(current_setting('app.tenant', true), '')";
    Result<String> inside =
        database.transaction("t07", session -> session.one(sql, row -> row.getString(0)));
    expect("tenant is set inside the transaction", inside.equals(Result.ok("t07")));
    boolean leaked = false;
    for (int i = 0; i < 64; i++) {
      leaked |= !database.run(s -> s.one(sql, row -> row.getString(0))).equals(Result.ok(""));
    }
    expect("tenant does not leak out of the transaction", !leaked);
  }

  private void valueRoundTrip() {
    byte[] large = new byte[1 << 20];
    new SplittableRandom(11).nextBytes(large);
    UUID id = UUID.fromString("0190a8f0-0000-7000-8000-00000000beef");
    String words = "zażółć gęślą jaźń ☃ 𝄞";
    Result<Mixed> mixed =
        database.run(
            session ->
                session.one(
                    "SELECT $1, $2, $3, $4, $5",
                    row ->
                        new Mixed(
                            row.getLong(0),
                            row.getString(1),
                            row.getBytes(2),
                            row.getUuid(3),
                            row.isNull(4)),
                    int8(Long.MIN_VALUE),
                    text(words),
                    bytea(large),
                    uuid(id),
                    new Param.Null(Param.INT4_OID)));
    expect(
        "int8, text, 1 MiB bytea, uuid and NULL round-trip",
        mixed instanceof Result.Ok<Mixed> ok
            && ok.value().number() == Long.MIN_VALUE
            && ok.value().text().equals(words)
            && Arrays.equals(ok.value().bytes(), large)
            && ok.value().uuid().equals(id)
            && ok.value().lastIsNull());
    expect("pool is usable after a large value", Workloads.point(database, 3).isOk());
  }

  private void regulatedRun() {
    AtomicInteger errors = new AtomicInteger();
    List<Thread> threads = new ArrayList<>();
    for (int task = 0; task < 16; task++) {
      SplittableRandom random = new SplittableRandom(100 + task);
      threads.add(
          Thread.startVirtualThread(
              () -> {
                for (int i = 0; i < 40; i++) {
                  String tenant = Workloads.tenant(random.nextInt(Workloads.TENANTS));
                  if (!Workloads.regulated(database, crypto, tenant, random).isOk()) {
                    errors.incrementAndGet();
                  }
                }
              }));
    }
    threads.forEach(Checks::join);
    expect("640 concurrent regulated requests succeed", errors.get() == 0);
  }

  private void ledgerVerifies() {
    long entries = 0;
    for (int index = 0; index < Workloads.TENANTS; index++) {
      String tenant = Workloads.tenant(index);
      Result<List<LedgerEntry>> ledger =
          database.run(
              session ->
                  session.query(
                      "SELECT seq, prev_hash, entry_hash, payload FROM ledger"
                          + " WHERE tenant = $1 ORDER BY seq",
                      row ->
                          new LedgerEntry(
                              row.getLong(0), row.getBytes(1), row.getBytes(2), row.getBytes(3)),
                      text(tenant)));
      Result<Workloads.Head> head =
          database.run(
              session ->
                  session.one(
                      "SELECT seq, hash FROM ledger_head WHERE tenant = $1",
                      Workloads.HEAD,
                      text(tenant)));
      if (!(ledger instanceof Result.Ok<List<LedgerEntry>> rows)
          || !(head instanceof Result.Ok<Workloads.Head> headRow)) {
        failures.add("ledger of " + tenant + " is unreadable: " + ledger + " " + head);
        return;
      }
      byte[] previous = new byte[32];
      long seq = 0;
      for (LedgerEntry entry : rows.value()) {
        seq++;
        if (entry.seq() != seq
            || !Arrays.equals(entry.previousHash(), previous)
            || !Arrays.equals(
                entry.entryHash(), FieldCrypto.ledgerHash(previous, tenant, entry.payload()))) {
          failures.add("ledger of " + tenant + " breaks at seq " + seq);
          return;
        }
        previous = entry.entryHash();
      }
      if (headRow.value().seq() != seq || !Arrays.equals(headRow.value().hash(), previous)) {
        failures.add("ledger head of " + tenant + " does not match its last entry");
        return;
      }
      entries += seq;
    }
    expect("ledgers hold entries", entries > 0);
    System.err.println("verified " + entries + " ledger entries across 64 tenants");
  }

  private void encryptionBindsRow() {
    Result<List<Patient>> sample =
        database.run(
            session ->
                session.query(
                    "SELECT id, tenant, ssn FROM patient ORDER BY id LIMIT 200",
                    row -> new Patient(row.getUuid(0), row.getString(1), row.getBytes(2))));
    if (!(sample instanceof Result.Ok<List<Patient>> ok) || ok.value().size() < 2) {
      failures.add("no patient sample to decrypt: " + sample);
      return;
    }
    List<Patient> patients = ok.value();
    boolean decrypts = true;
    boolean swappedRejected = true;
    for (int i = 0; i < patients.size(); i++) {
      Patient patient = patients.get(i);
      UUID otherId = patients.get((i + 1) % patients.size()).id();
      decrypts &= ssnMatches(patient, patient.id());
      swappedRejected &= !ssnMatches(patient, otherId);
    }
    expect("sampled ssn values decrypt with their own row id", decrypts);
    expect("sampled ssn values do not decrypt with a swapped row id", swappedRejected);
  }

  private boolean ssnMatches(Patient patient, UUID rowId) {
    try {
      byte[] plain =
          crypto.decrypt(
              patient.ssn(),
              FieldCrypto.associatedData(patient.tenant(), "patient", "ssn", rowId));
      return new String(plain, UTF_8).matches("\\d{3}-\\d{2}-\\d{4}");
    } catch (GeneralSecurityException e) {
      return false;
    }
  }

  private void wireProtocol(ConnInfo info) {
    if (!(PgConnection.connect(info) instanceof Result.Ok<PgConnection> connected)) {
      failures.add("wire connection for protocol checks failed");
      return;
    }
    try (PgConnection connection = connected.value()) {
      expect("server reports UTF8", "UTF8".equals(connection.serverParameter("client_encoding")));
      expect("backend key data arrived", connection.backendPid() != 0);
      List<Param[]> sets = new ArrayList<>();
      for (int divisor : new int[] {1, 2, 0, 4}) {
        sets.add(new Param[] {int4(divisor)});
      }
      List<Result<List<Integer>>> independent =
          connection.queryIndependently("SELECT 100 / $1", row -> row.getInt(0), sets);
      expect(
          "four queued requests: three succeed, the third fails alone",
          independent.size() == 4
              && independent.get(0).equals(Result.ok(List.of(100)))
              && independent.get(1).equals(Result.ok(List.of(50)))
              && hasState(independent.get(2), "22012")
              && independent.get(3).equals(Result.ok(List.of(25))));
      Result<List<Integer>> together =
          connection.queryMany("SELECT 100 / $1", row -> row.getInt(0), sets);
      expect("one Sync: the batch fails together", hasState(together, "22012"));
      expect("status is idle after a failed batch", connection.transactionStatus() == 'I');
      Result<Long> wrongGetter =
          connection.one(Workloads.SELECT_WORLD, row -> row.getLong(0), int4(1));
      expect(
          "a getter of the wrong type is an Err, not garbage",
          wrongGetter instanceof Result.Err<Long> err
              && err.error().kind() == DbError.Kind.CLIENT);
      expect(
          "wrong parameter type is refused before sending",
          !connection.one(Workloads.SELECT_WORLD, Workloads.WORLD, int8(1)).isOk());
      expect(
          "wrong parameter count is refused",
          !connection.one("SELECT $1 + $2", row -> row.getInt(0), int4(1)).isOk());
      expect("syntax error is an Err", hasState(connection.execute("SELEKT 1"), "42601"));
      expect(
          "connection is usable after all of the above",
          connection.one(Workloads.SELECT_WORLD, Workloads.WORLD, int4(1)).isOk());
      List<Param[]> many = new ArrayList<>();
      for (int i = 1; i <= 5000; i++) {
        many.add(new Param[] {int4(i)});
      }
      Result<List<Workloads.World>> pipelined =
          connection.queryMany(Workloads.SELECT_WORLD, Workloads.WORLD, many);
      expect(
          "5,000 pipelined selects before one Sync",
          pipelined instanceof Result.Ok<List<Workloads.World>> ok
              && ok.value().size() == 5000
              && ok.value().getLast().id() == 5000);
      many.addAll(many);
      many.add(many.getFirst());
      expect(
          "a pipeline deep enough to deadlock is refused",
          !connection.queryMany(Workloads.SELECT_WORLD, Workloads.WORLD, many).isOk()
              && !connection.isBroken());
      terminatedBackend(info, connection);
    }
  }

  private void terminatedBackend(ConnInfo info, PgConnection killer) {
    if (!(PgConnection.connect(info) instanceof Result.Ok<PgConnection> connected)) {
      failures.add("victim connection failed");
      return;
    }
    try (PgConnection victim = connected.value()) {
      Result<Integer> killed =
          killer.one(
              "SELECT pg_terminate_backend($1)::int", row -> row.getInt(0), int4(victim.backendPid()));
      expect("backend terminated", killed.equals(Result.ok(1)));
      Result<Workloads.World> afterKill = victim.one(Workloads.SELECT_WORLD, Workloads.WORLD, int4(1));
      System.err.println("query on a terminated backend: " + afterKill);
      expect("a terminated backend gives an Err and a broken connection",
          !afterKill.isOk() && victim.isBroken());
      expect(
          "a broken connection keeps refusing",
          !victim.one(Workloads.SELECT_WORLD, Workloads.WORLD, int4(1)).isOk());
    }
  }

  private static Workloads.World world(int id, int[] stored) {
    return new Workloads.World(id, stored[id]);
  }

  private static boolean hasState(Result<?> result, String sqlState) {
    return result instanceof Result.Err<?> err && err.error().sqlState().equals(sqlState);
  }

  private void expect(String what, boolean holds) {
    if (holds) {
      passed++;
    } else {
      failures.add(what);
    }
  }

  private static void join(Thread thread) {
    try {
      thread.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while waiting for check tasks", e);
    }
  }
}
