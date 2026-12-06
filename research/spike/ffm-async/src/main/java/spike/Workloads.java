package spike;

import static spike.Param.OID_BYTEA;
import static spike.Param.OID_INT4;
import static spike.Param.OID_INT8;
import static spike.Param.OID_TEXT;
import static spike.Param.OID_UUID;
import static spike.Param.bytea;
import static spike.Param.int4;
import static spike.Param.int8;
import static spike.Param.text;
import static spike.Param.uuid;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

final class Workloads {

  record World(int id, int randomNumber) {}

  record Head(long seq, byte[] hash) {}

  static final int WORLD_ROWS = 10_000;
  static final int TENANTS = 64;

  static final Statement POINT = Statement.of("SELECT id, randomnumber FROM world WHERE id = $1", OID_INT4);
  static final Statement UPDATE_WORLD =
      Statement.of("UPDATE world SET randomnumber = $1 WHERE id = $2", OID_INT4, OID_INT4);
  static final Statement INSERT_PATIENT =
      Statement.of(
          "INSERT INTO patient (id, tenant, name, ssn) VALUES ($1, $2, $3, $4)",
          OID_UUID, OID_TEXT, OID_TEXT, OID_BYTEA);
  static final Statement LOCK_HEAD =
      Statement.of("SELECT seq, hash FROM ledger_head WHERE tenant = $1 FOR UPDATE", OID_TEXT);
  static final Statement INSERT_LEDGER =
      Statement.of(
          "INSERT INTO ledger (tenant, seq, prev_hash, entry_hash, payload) VALUES ($1, $2, $3, $4, $5)",
          OID_TEXT, OID_INT8, OID_BYTEA, OID_BYTEA, OID_BYTEA);
  static final Statement UPDATE_HEAD =
      Statement.of("UPDATE ledger_head SET seq = $1, hash = $2 WHERE tenant = $3", OID_INT8, OID_BYTEA, OID_TEXT);

  static final Query.Mapper<World> WORLD = rows -> new World(rows.int4(only(rows), 0), rows.int4(0, 1));
  static final Query.Mapper<Head> HEAD = rows -> new Head(rows.int8(only(rows), 0), rows.bytes(0, 1));

  private Workloads() {}

  static String tenant(int index) {
    return index < 10 ? "t0" + index : "t" + index;
  }

  static String ssnFor(UUID id) {
    return String.format("%09d", Math.floorMod(id.getLeastSignificantBits(), 1_000_000_000L));
  }

  static Result<World> point(Pool pool, int id) {
    return pool.query(POINT, WORLD, int4(id));
  }

  static Result<World[]> multi(Pool pool, int[] ids) {
    @SuppressWarnings("unchecked")
    Query<World>[] queries = new Query[ids.length];
    for (int i = 0; i < ids.length; i++) {
      queries[i] = Query.of(POINT, WORLD, int4(ids[i]));
    }
    return pool.run(queries)
        .then(
            _ -> {
              World[] worlds = new World[queries.length];
              for (int i = 0; i < worlds.length; i++) {
                worlds[i] = queries[i].value();
              }
              return Result.ok(worlds);
            });
  }

  static Result<World> update(Pool pool, int id, int newNumber) {
    return pool.transaction(
        null,
        tx ->
            tx.query(POINT, WORLD, int4(id))
                .then(world -> tx.run(Query.exec(UPDATE_WORLD, int4(newNumber), int4(id))).then(_ -> Result.ok(world))));
  }

  static Result<Long> regulated(Pool pool, String tenant, UUID id, byte[] payload, boolean batched) {
    byte[] ssn =
        Crypto.encrypt(
            Crypto.associatedData(tenant, "patient", "ssn", id), ssnFor(id).getBytes(StandardCharsets.UTF_8));
    return pool.transaction(
        tenant,
        tx -> {
          Query<Head> lock = Query.of(LOCK_HEAD, HEAD, text(tenant));
          Query<Void> patient = Query.exec(INSERT_PATIENT, uuid(id), text(tenant), text("patient " + id), bytea(ssn));
          return each(tx, batched, patient, lock)
              .then(
                  _ -> {
                    Head head = lock.value();
                    long seq = head.seq() + 1;
                    byte[] hash = Crypto.ledgerHash(head.hash(), tenant, payload);
                    return each(
                            tx,
                            batched,
                            Query.exec(
                                INSERT_LEDGER, text(tenant), int8(seq), bytea(head.hash()), bytea(hash), bytea(payload)),
                            Query.exec(UPDATE_HEAD, int8(seq), bytea(hash), text(tenant)))
                        .then(_ -> Result.ok(seq));
                  });
        });
  }

  private static Result<Void> each(Tx tx, boolean batched, Query<?>... queries) {
    if (batched) {
      return tx.run(queries);
    }
    Result<Void> outcome = Result.ok(null);
    for (Query<?> query : queries) {
      outcome = outcome.then(_ -> tx.run(query));
    }
    return outcome;
  }

  private static int only(Rows rows) {
    if (rows.count() != 1) {
      throw new IllegalStateException("expected exactly one row, got " + rows.count());
    }
    return 0;
  }
}
