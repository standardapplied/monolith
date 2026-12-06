package spike.api;

import java.util.function.Function;

public sealed interface Result<T> {

  record Ok<T>(T value) implements Result<T> {}

  record Err<T>(DbError error) implements Result<T> {}

  static <T> Result<T> ok(T value) {
    return new Ok<>(value);
  }

  static <T> Result<T> err(DbError error) {
    return new Err<>(error);
  }

  default boolean isOk() {
    return this instanceof Ok<T>;
  }

  default <U> Result<U> map(Function<? super T, ? extends U> mapper) {
    return switch (this) {
      case Ok<T> ok -> new Ok<>(mapper.apply(ok.value()));
      case Err<T> err -> new Err<>(err.error());
    };
  }

  default <U> Result<U> flatMap(Function<? super T, Result<U>> mapper) {
    return switch (this) {
      case Ok<T> ok -> mapper.apply(ok.value());
      case Err<T> err -> new Err<>(err.error());
    };
  }

  default T orElseThrow() {
    return switch (this) {
      case Ok<T> ok -> ok.value();
      case Err<T> err -> throw new IllegalStateException(err.error().toString());
    };
  }
}
