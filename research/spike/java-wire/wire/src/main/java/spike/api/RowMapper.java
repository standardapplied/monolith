package spike.api;

@FunctionalInterface
public interface RowMapper<T> {
  T map(Row row);
}
