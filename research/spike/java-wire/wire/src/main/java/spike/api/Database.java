package spike.api;

import java.util.function.Function;

public interface Database extends AutoCloseable {

  String arm();

  <T> Result<T> run(Function<Session, Result<T>> work);

  /**
   * Runs the work in one transaction, committed when it returns Ok and rolled back otherwise. A
   * non-null tenant is set as the transaction-local {@code app.tenant}.
   */
  <T> Result<T> transaction(String tenant, Function<Session, Result<T>> work);

  @Override
  void close();
}
