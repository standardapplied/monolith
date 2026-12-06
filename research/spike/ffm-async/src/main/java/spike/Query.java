package spike;

final class Query<T> {

  interface Mapper<T> {
    T map(Rows rows);
  }

  final Statement statement;
  final Param[] params;
  private final Mapper<T> mapper;
  private T value;

  private Query(Statement statement, Mapper<T> mapper, Param[] params) {
    if (params.length != statement.oids.length) {
      throw new IllegalArgumentException(
          "expected " + statement.oids.length + " parameters, got " + params.length + ": " + statement.sql);
    }
    if (params.length > Conn.MAX_PARAMS) {
      throw new IllegalArgumentException("at most " + Conn.MAX_PARAMS + " parameters are supported");
    }
    for (int i = 0; i < params.length; i++) {
      if (params[i].oid() != statement.oids[i]) {
        throw new IllegalArgumentException(
            "parameter " + (i + 1) + " has type OID " + params[i].oid() + ", statement declares "
                + statement.oids[i] + ": " + statement.sql);
      }
    }
    this.statement = statement;
    this.mapper = mapper;
    this.params = params;
  }

  static <T> Query<T> of(Statement statement, Mapper<T> mapper, Param... params) {
    return new Query<>(statement, mapper, params);
  }

  static Query<Void> exec(Statement statement, Param... params) {
    return new Query<>(statement, rows -> null, params);
  }

  void accept(Rows rows) {
    value = mapper.map(rows);
  }

  T value() {
    return value;
  }
}
