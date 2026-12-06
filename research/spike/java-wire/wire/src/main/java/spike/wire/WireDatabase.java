package spike.wire;

import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import spike.api.ConnInfo;
import spike.api.Database;
import spike.api.DbError;
import spike.api.Result;
import spike.api.Session;

/** A pool of at most {@code poolSize} wire connections, handed out first come, first served. */
public final class WireDatabase implements Database {

  private final ConnInfo info;
  private final Semaphore permits;
  private final ConcurrentLinkedDeque<PgConnection> idle = new ConcurrentLinkedDeque<>();

  private WireDatabase(ConnInfo info, int poolSize) {
    this.info = info;
    this.permits = new Semaphore(poolSize, true);
  }

  public static Result<Database> open(ConnInfo info, int poolSize) {
    if (poolSize < 1) {
      return Result.err(DbError.client("pool size must be at least 1"));
    }
    WireDatabase database = new WireDatabase(info, poolSize);
    for (int i = 0; i < poolSize; i++) {
      switch (PgConnection.connect(info)) {
        case Result.Ok<PgConnection> connected -> database.idle.add(connected.value());
        case Result.Err<PgConnection> failed -> {
          database.close();
          return Result.err(failed.error());
        }
      }
    }
    return Result.ok(database);
  }

  @Override
  public String arm() {
    return "java-wire";
  }

  @Override
  public <T> Result<T> run(Function<Session, Result<T>> work) {
    return borrow(work);
  }

  @Override
  public <T> Result<T> transaction(String tenant, Function<Session, Result<T>> work) {
    return borrow(
        session -> {
          PgConnection connection = (PgConnection) session;
          DbError beginError = connection.begin(tenant);
          if (beginError != null) {
            return Result.err(beginError);
          }
          Result<T> result;
          try {
            result = work.apply(connection);
          } catch (RuntimeException e) {
            connection.rollback();
            throw e;
          }
          if (!result.isOk()) {
            connection.rollback();
            return result;
          }
          DbError commitError = connection.commit();
          return commitError == null ? result : Result.err(commitError);
        });
  }

  @Override
  public void close() {
    for (PgConnection connection = idle.poll(); connection != null; connection = idle.poll()) {
      connection.close();
    }
  }

  private <T> Result<T> borrow(Function<Session, Result<T>> work) {
    try {
      permits.acquire();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Result.err(DbError.client("interrupted while waiting for a connection"));
    }
    PgConnection connection = idle.pollFirst();
    try {
      if (connection == null) {
        Result<PgConnection> connected = PgConnection.connect(info);
        if (connected instanceof Result.Err<PgConnection> failed) {
          return Result.err(failed.error());
        }
        connection = connected.orElseThrow();
      }
      return work.apply(connection);
    } finally {
      if (connection != null) {
        connection.rollback();
        if (connection.isBroken() || connection.transactionStatus() != 'I') {
          connection.close();
        } else {
          idle.addFirst(connection);
        }
      }
      permits.release();
    }
  }
}
