package spike;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import spike.Result.Err;
import spike.Result.Ok;

final class Pool implements AutoCloseable {

  private final String conninfo;
  private final int size;
  private final Poller[] pollers;
  private final ConcurrentLinkedDeque<Conn> idle = new ConcurrentLinkedDeque<>();
  private final Semaphore available = new Semaphore(0, true);
  private final ExecutorService blocking =
      Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("pg-connect").factory());
  private int opened;

  private Pool(String conninfo, int size, int pollers) {
    this.conninfo = conninfo;
    this.size = size;
    this.pollers = new Poller[pollers];
    for (int i = 0; i < pollers; i++) {
      this.pollers[i] = new Poller("pg-poller-" + i);
    }
  }

  static Result<Pool> open(String conninfo, int size, int pollers) {
    if (size < 1 || pollers < 1) {
      throw new IllegalArgumentException("pool size and poller count must be positive");
    }
    Pool pool = new Pool(conninfo, size, pollers);
    return CompletableFuture.supplyAsync(pool::fill, pool.blocking).join();
  }

  <T> Result<T> use(Function<Conn, Result<T>> work) {
    try {
      available.acquire();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Result.err("POOL", "interrupted while waiting for a connection");
    }
    Conn conn = idle.pollFirst();
    try {
      return work.apply(conn);
    } finally {
      release(conn);
    }
  }

  Result<Void> run(Query<?>... queries) {
    return use(conn -> conn.run(queries));
  }

  <T> Result<T> query(Statement statement, Query.Mapper<T> mapper, Param... params) {
    Query<T> query = Query.of(statement, mapper, params);
    return run(query).then(_ -> Result.ok(query.value()));
  }

  <T> Result<T> transaction(String tenant, Function<Tx, Result<T>> body) {
    return use(
        conn -> {
          Tx tx = new Tx(conn, tenant);
          Result<T> outcome;
          try {
            outcome = body.apply(tx);
          } catch (RuntimeException e) {
            tx.rollback();
            throw e;
          }
          return switch (outcome) {
            case Ok<T> ok -> tx.commit().then(_ -> ok);
            case Err<T> err -> {
              tx.rollback();
              yield err;
            }
          };
        });
  }

  @Override
  public void close() {
    CompletableFuture.runAsync(
            () -> {
              for (int i = 0; i < size; i++) {
                Conn conn = idle.pollFirst();
                if (conn != null) {
                  conn.close();
                }
              }
            },
            blocking)
        .join();
    blocking.shutdown();
  }

  private Result<Pool> fill() {
    for (int i = 0; i < size; i++) {
      switch (connect()) {
        case Ok<Conn> ok -> offer(ok.value());
        case Err<Conn> err -> {
          return Result.err(err.error());
        }
      }
    }
    return Result.ok(this);
  }

  private Result<Conn> connect() {
    return Conn.open(conninfo, pollers[opened++ % pollers.length]);
  }

  private void offer(Conn conn) {
    idle.addFirst(conn);
    available.release();
  }

  private void release(Conn conn) {
    if (!conn.isBroken() && !conn.inTransaction()) {
      offer(conn);
      return;
    }
    blocking.execute(
        () -> {
          conn.close();
          while (true) {
            if (connect() instanceof Ok<Conn> ok) {
              offer(ok.value());
              return;
            }
            try {
              Thread.sleep(1000);
            } catch (InterruptedException e) {
              return;
            }
          }
        });
  }
}
