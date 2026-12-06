package spike.bench;

import static java.nio.charset.StandardCharsets.UTF_8;
import static spike.api.Param.bytea;
import static spike.api.Param.int4;
import static spike.api.Param.int8;
import static spike.api.Param.text;
import static spike.api.Param.uuid;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import spike.api.Database;
import spike.api.DbError;
import spike.api.Param;
import spike.api.Result;
import spike.api.RowMapper;

final class Workloads {

  static final int WORLD_ROWS = 10_000;
  static final int TENANTS = 64;
  static final int MULTI_QUERIES = 20;
  static final String SELECT_WORLD = "SELECT id, randomnumber FROM world WHERE id = $1";
  static final String UPDATE_WORLD = "UPDATE world SET randomnumber = $1 WHERE id = $2";
  static final String INSERT_PATIENT =
      "INSERT INTO patient (id, tenant, name, ssn) VALUES ($1, $2, $3, $4)";
  static final String LOCK_HEAD = "SELECT seq, hash FROM ledger_head WHERE tenant = $1 FOR UPDATE";
  static final String INSERT_LEDGER =
      "INSERT INTO ledger (tenant, seq, prev_hash, entry_hash, payload)"
          + " VALUES ($1, $2, $3, $4, $5)";
  static final String UPDATE_HEAD = "UPDATE ledger_head SET seq = $1, hash = $2 WHERE tenant = $3";
  static final RowMapper<World> WORLD = row -> new World(row.getInt(0), row.getInt(1));
  static final RowMapper<Head> HEAD = row -> new Head(row.getLong(0), row.getBytes(1));

  private static final List<String> SCHEMA =
      List.of(
          "DROP TABLE IF EXISTS world, patient, ledger_head, ledger",
          "CREATE TABLE world (id int PRIMARY KEY, randomnumber int NOT NULL)",
          "CREATE TABLE patient (id uuid PRIMARY KEY, tenant text NOT NULL, name text NOT NULL,"
              + " ssn bytea NOT NULL)",
          "CREATE TABLE ledger_head (tenant text PRIMARY KEY, seq bigint NOT NULL,"
              + " hash bytea NOT NULL)",
          "CREATE TABLE ledger (tenant text NOT NULL, seq bigint NOT NULL,"
              + " prev_hash bytea NOT NULL, entry_hash bytea NOT NULL, payload bytea NOT NULL,"
              + " PRIMARY KEY (tenant, seq))",
          "INSERT INTO world SELECT g, 1 + floor(random() * 10000)::int"
              + " FROM generate_series(1, 10000) g",
          "INSERT INTO ledger_head SELECT 't' || lpad(g::text, 2, '0'), 0,"
              + " decode(repeat('00', 32), 'hex') FROM generate_series(0, 63) g",
          "ANALYZE");

  record World(int id, int randomNumber) {}

  record Head(long seq, byte[] hash) {}

  @FunctionalInterface
  interface Request {
    Result<?> issue(SplittableRandom random);
  }

  private Workloads() {}

  static Result<Long> setup(Database database) {
    Result<Long> result = Result.ok(0L);
    for (String statement : SCHEMA) {
      result = result.flatMap(_ -> database.run(session -> session.execute(statement)));
    }
    return result;
  }

  static Request request(String workload, Database database, FieldCrypto crypto) {
    return switch (workload) {
      case "point" -> random -> point(database, randomId(random));
      case "multi20" -> random -> multi(database, randomIds(random));
      case "update" -> random -> update(database, randomId(random), randomId(random));
      case "regulated" -> random -> regulated(database, crypto, tenant(random), random);
      default -> throw new IllegalArgumentException("unknown workload: " + workload);
    };
  }

  static Result<World> point(Database database, int id) {
    return database.run(session -> session.one(SELECT_WORLD, WORLD, int4(id)));
  }

  static Result<List<World>> multi(Database database, int[] ids) {
    List<Param[]> sets = new ArrayList<>(ids.length);
    for (int id : ids) {
      sets.add(new Param[] {int4(id)});
    }
    return database.run(session -> session.queryMany(SELECT_WORLD, WORLD, sets));
  }

  static Result<World> update(Database database, int id, int newValue) {
    return database.transaction(
        null,
        session ->
            session
                .one(SELECT_WORLD, WORLD, int4(id))
                .flatMap(_ -> session.execute(UPDATE_WORLD, int4(newValue), int4(id)))
                .flatMap(Workloads::requireOneRow)
                .map(_ -> new World(id, newValue)));
  }

  static Result<Long> regulated(
      Database database, FieldCrypto crypto, String tenant, SplittableRandom random) {
    ThreadLocalRandom ids = ThreadLocalRandom.current();
    UUID id = new UUID(ids.nextLong(), ids.nextLong());
    String name = "patient-" + random.nextInt(1_000_000);
    byte[] ssn =
        String.format(
                "%03d-%02d-%04d", random.nextInt(1000), random.nextInt(100), random.nextInt(10000))
            .getBytes(UTF_8);
    byte[] encrypted =
        crypto.encrypt(ssn, FieldCrypto.associatedData(tenant, "patient", "ssn", id));
    byte[] payload = ("patient " + id + " admitted").getBytes(UTF_8);
    return database.transaction(
        tenant,
        session ->
            session
                .execute(INSERT_PATIENT, uuid(id), text(tenant), text(name), bytea(encrypted))
                .flatMap(_ -> session.one(LOCK_HEAD, HEAD, text(tenant)))
                .flatMap(
                    head -> {
                      long seq = head.seq() + 1;
                      byte[] hash = FieldCrypto.ledgerHash(head.hash(), tenant, payload);
                      return session
                          .execute(
                              INSERT_LEDGER,
                              text(tenant),
                              int8(seq),
                              bytea(head.hash()),
                              bytea(hash),
                              bytea(payload))
                          .flatMap(
                              _ -> session.execute(UPDATE_HEAD, int8(seq), bytea(hash), text(tenant)))
                          .flatMap(Workloads::requireOneRow)
                          .map(_ -> seq);
                    }));
  }

  static String tenant(int index) {
    return String.format("t%02d", index);
  }

  static int[] randomIds(SplittableRandom random) {
    int[] ids = new int[MULTI_QUERIES];
    for (int i = 0; i < ids.length; i++) {
      ids[i] = randomId(random);
    }
    return ids;
  }

  private static String tenant(SplittableRandom random) {
    return tenant(random.nextInt(TENANTS));
  }

  private static int randomId(SplittableRandom random) {
    return 1 + random.nextInt(WORLD_ROWS);
  }

  private static Result<Long> requireOneRow(long rows) {
    return rows == 1
        ? Result.ok(rows)
        : Result.err(DbError.client("expected one affected row, got " + rows));
  }
}
