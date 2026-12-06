package spike;

import java.util.function.Function;

sealed interface Result<T> {

  record Ok<T>(T value) implements Result<T> {}

  record Err<T>(DbError error) implements Result<T> {}

  record DbError(String sqlState, String message) {}

  static <T> Result<T> ok(T value) {
    return new Ok<>(value);
  }

  static <T> Result<T> err(DbError error) {
    return new Err<>(error);
  }

  static <T> Result<T> err(String sqlState, String message) {
    return new Err<>(new DbError(sqlState, message));
  }

  default <U> Result<U> then(Function<T, Result<U>> next) {
    return switch (this) {
      case Ok<T> ok -> next.apply(ok.value());
      case Err<T> err -> new Err<>(err.error());
    };
  }
}
