package spike.api;

import java.util.List;

/** One borrowed connection; confined to the thread that received it. */
public interface Session {

  <T> Result<List<T>> query(String sql, RowMapper<T> mapper, Param... params);

  /** Exactly one row, otherwise an error. */
  <T> Result<T> one(String sql, RowMapper<T> mapper, Param... params);

  /**
   * Runs the statement once per parameter set and returns all rows in order. A backend that can
   * pipeline sends every set before reading; outside a transaction the sets then succeed or fail
   * together.
   */
  <T> Result<List<T>> queryMany(String sql, RowMapper<T> mapper, List<Param[]> parameterSets);

  Result<Long> execute(String sql, Param... params);
}
