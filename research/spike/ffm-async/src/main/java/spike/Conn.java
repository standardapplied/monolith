package spike;

import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static spike.Libpq.MEM;

import java.lang.foreign.Arena;
import java.util.BitSet;
import spike.Result.DbError;

final class Conn {

  static final int MAX_PARAMS = 32;
  private static final DbError ABORTED = new DbError("PIPELINE_ABORTED", "skipped after an earlier error in the pipeline");
  private static final String CONNECTION_FAILURE = "08006";

  final int socket;
  final long event;
  volatile int readiness;
  volatile Thread waiter;

  private final long pg;
  private final Arena arena;
  private final Poller poller;
  private final BitSet prepared = new BitSet();
  private final Rows rows = new Rows();
  private final long values;
  private final long lengths;
  private final long formats;
  private long scratch;
  private long scratchSize;
  private DbError broken;

  private Conn(long pg, Poller poller) {
    this.pg = pg;
    this.poller = poller;
    this.socket = Libpq.socket(pg);
    this.arena = Arena.ofAuto();
    this.event = arena.allocate(Poller.EVENT_SIZE).address();
    this.values = arena.allocate(JAVA_LONG, MAX_PARAMS).address();
    this.lengths = arena.allocate(JAVA_INT, MAX_PARAMS).address();
    this.formats = arena.allocate(JAVA_INT, MAX_PARAMS).address();
    for (int i = 0; i < MAX_PARAMS; i++) {
      MEM.set(JAVA_INT, formats + 4L * i, 1);
    }
    reserve(8192);
  }

  static Result<Conn> open(String conninfo, Poller poller) {
    requirePlatformThread();
    long pg;
    try (Arena temporary = Arena.ofConfined()) {
      pg = Libpq.connectdb(temporary.allocateFrom(conninfo).address());
    }
    if (pg == 0) {
      return Result.err(CONNECTION_FAILURE, "PQconnectdb returned NULL");
    }
    if (Libpq.status(pg) != Libpq.CONNECTION_OK
        || Libpq.setnonblocking(pg, 1) != 0
        || Libpq.enterPipelineMode(pg) != 1) {
      String message = Libpq.errorMessage(pg);
      Libpq.finish(pg);
      return Result.err(CONNECTION_FAILURE, message);
    }
    Conn conn = new Conn(pg, poller);
    poller.register(conn);
    return Result.ok(conn);
  }

  void close() {
    requirePlatformThread();
    poller.unregister(this);
    Libpq.finish(pg);
  }

  boolean isBroken() {
    return broken != null;
  }

  boolean inTransaction() {
    return Libpq.transactionStatus(pg) != Libpq.PQTRANS_IDLE;
  }

  Result<Void> run(Query<?>... queries) {
    if (broken != null) {
      return Result.err(broken);
    }
    boolean[] preparing = new boolean[queries.length];
    for (int i = 0; i < queries.length && broken == null; i++) {
      preparing[i] = send(queries[i]);
    }
    if (broken == null && Libpq.pipelineSync(pg) != 1) {
      fail();
    }
    if (broken != null) {
      return Result.err(broken);
    }
    flush();
    DbError first = null;
    for (int i = 0; i < queries.length; i++) {
      if (preparing[i]) {
        DbError error = drain(null);
        if (error != null) {
          prepared.clear(queries[i].statement.id);
        }
        first = first == null ? error : first;
      }
      DbError error = drain(queries[i]);
      first = first == null ? error : first;
    }
    drainSync();
    if (broken != null) {
      return Result.err(broken);
    }
    return first == null ? Result.ok(null) : Result.err(first);
  }

  private boolean send(Query<?> query) {
    Statement statement = query.statement;
    boolean preparing = !prepared.get(statement.id);
    if (preparing) {
      if (Libpq.sendPrepare(pg, statement.namePointer, statement.sqlPointer, statement.oids.length, statement.oidsPointer)
          != 1) {
        fail();
        return false;
      }
      prepared.set(statement.id);
    }
    Param[] params = query.params;
    long size = 0;
    for (Param param : params) {
      size += param.length();
    }
    reserve(size);
    long address = scratch;
    for (int i = 0; i < params.length; i++) {
      Param param = params[i];
      param.write(address);
      MEM.set(JAVA_LONG, values + 8L * i, address);
      MEM.set(JAVA_INT, lengths + 4L * i, param.length());
      address += param.length();
    }
    if (Libpq.sendQueryPrepared(pg, statement.namePointer, params.length, values, lengths, formats) != 1) {
      fail();
    }
    return preparing;
  }

  private void flush() {
    int pending;
    while ((pending = Libpq.flush(pg)) == 1) {
      int ready = poller.await(this, Poller.READABLE | Poller.WRITABLE);
      if (ready == 0) {
        fail("interrupted while sending");
        return;
      }
      if ((ready & ~Poller.WRITABLE) != 0 && Libpq.consumeInput(pg) == 0) {
        fail();
        return;
      }
    }
    if (pending < 0) {
      fail();
    }
  }

  private long awaitResult() {
    while (broken == null && Libpq.isBusy(pg) != 0) {
      if (poller.await(this, Poller.READABLE) == 0) {
        fail("interrupted while waiting for a result");
      } else if (Libpq.consumeInput(pg) == 0) {
        fail();
      }
    }
    return broken == null ? Libpq.getResult(pg) : 0;
  }

  private DbError drain(Query<?> query) {
    DbError first = null;
    long result;
    while ((result = awaitResult()) != 0) {
      try {
        DbError error = read(result, query);
        first = first == null ? error : first;
      } finally {
        Libpq.clear(result);
      }
    }
    return first;
  }

  private DbError read(long result, Query<?> query) {
    int status = Libpq.resultStatus(result);
    if (status == Libpq.PGRES_PIPELINE_ABORTED) {
      return ABORTED;
    }
    if (status != Libpq.PGRES_COMMAND_OK && status != Libpq.PGRES_TUPLES_OK) {
      return new DbError(Libpq.resultSqlState(result), Libpq.resultErrorMessage(result));
    }
    if (query == null) {
      return null;
    }
    rows.bind(result);
    try {
      query.accept(rows);
      return null;
    } catch (RuntimeException e) {
      return new DbError("MAPPER", e.toString());
    } finally {
      rows.bind(0);
    }
  }

  private void drainSync() {
    long result = awaitResult();
    if (result == 0) {
      fail("pipeline ended without a sync result");
      return;
    }
    try {
      if (Libpq.resultStatus(result) != Libpq.PGRES_PIPELINE_SYNC) {
        fail("expected a pipeline sync result, got status " + Libpq.resultStatus(result));
      }
    } finally {
      Libpq.clear(result);
    }
  }

  private void reserve(long size) {
    if (size > scratchSize) {
      scratchSize = Math.max(size, scratchSize * 2);
      scratch = arena.allocate(scratchSize).address();
    }
  }

  private void fail() {
    fail(Libpq.errorMessage(pg));
  }

  private void fail(String message) {
    if (broken == null) {
      broken = new DbError(CONNECTION_FAILURE, message);
    }
  }

  private static void requirePlatformThread() {
    if (Thread.currentThread().isVirtual()) {
      throw new IllegalStateException("blocking libpq calls must run on a platform thread");
    }
  }
}
