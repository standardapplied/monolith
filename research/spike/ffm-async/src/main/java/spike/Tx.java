package spike;

import spike.Result.DbError;
import spike.Result.Err;

final class Tx {

  private static final Statement BEGIN = Statement.of("BEGIN");
  private static final Statement COMMIT = Statement.of("COMMIT");
  private static final Statement ROLLBACK = Statement.of("ROLLBACK");
  private static final Statement SET_TENANT =
      Statement.of("SELECT set_config('app.tenant', $1, true)", Param.OID_TEXT);

  private final Conn conn;
  private final String tenant;
  private boolean begun;
  private DbError failure;

  Tx(Conn conn, String tenant) {
    this.conn = conn;
    this.tenant = tenant;
  }

  Result<Void> run(Query<?>... queries) {
    if (failure != null) {
      return Result.err(failure);
    }
    Result<Void> outcome = conn.run(begun ? queries : withPrelude(queries));
    begun = true;
    if (outcome instanceof Err<Void> err) {
      failure = err.error();
    }
    return outcome;
  }

  <T> Result<T> query(Statement statement, Query.Mapper<T> mapper, Param... params) {
    Query<T> query = Query.of(statement, mapper, params);
    return run(query).then(_ -> Result.ok(query.value()));
  }

  Result<Void> commit() {
    if (failure != null) {
      rollback();
      return Result.err(failure);
    }
    return begun ? conn.run(Query.exec(COMMIT)) : Result.ok(null);
  }

  void rollback() {
    if (begun) {
      conn.run(Query.exec(ROLLBACK));
    }
  }

  private Query<?>[] withPrelude(Query<?>[] queries) {
    int prelude = tenant == null ? 1 : 2;
    Query<?>[] all = new Query<?>[prelude + queries.length];
    all[0] = Query.exec(BEGIN);
    if (tenant != null) {
      all[1] = Query.exec(SET_TENANT, Param.text(tenant));
    }
    System.arraycopy(queries, 0, all, prelude, queries.length);
    return all;
  }
}
