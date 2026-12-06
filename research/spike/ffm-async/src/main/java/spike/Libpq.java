package spike;

import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_INT_UNALIGNED;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.ByteOrder;

final class Libpq {

  static final MemorySegment MEM = MemorySegment.NULL.reinterpret(Long.MAX_VALUE);
  static final ValueLayout.OfInt INT_BE = JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  static final ValueLayout.OfLong LONG_BE = JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

  static final int CONNECTION_OK = 0;
  static final int PGRES_COMMAND_OK = 1;
  static final int PGRES_TUPLES_OK = 2;
  static final int PGRES_PIPELINE_SYNC = 10;
  static final int PGRES_PIPELINE_ABORTED = 11;
  static final int PG_DIAG_SQLSTATE = 'C';
  static final int PQTRANS_IDLE = 0;

  private static final Linker LINKER = Linker.nativeLinker();
  private static final SymbolLookup PQ =
      SymbolLookup.libraryLookup(System.getProperty("spike.libpq", "libpq.so.5"), Arena.global());
  private static final Linker.Option ACCESSOR = Linker.Option.critical(false);

  private static final FunctionDescriptor INT_OF_POINTER = FunctionDescriptor.of(JAVA_INT, JAVA_LONG);
  private static final FunctionDescriptor POINTER_OF_POINTER = FunctionDescriptor.of(JAVA_LONG, JAVA_LONG);
  private static final FunctionDescriptor VOID_OF_POINTER = FunctionDescriptor.ofVoid(JAVA_LONG);
  private static final FunctionDescriptor INT_OF_CELL = FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT);

  private static final MethodHandle CONNECTDB = pq("PQconnectdb", POINTER_OF_POINTER);
  private static final MethodHandle FINISH = pq("PQfinish", VOID_OF_POINTER);
  private static final MethodHandle STATUS = pq("PQstatus", INT_OF_POINTER);
  private static final MethodHandle TRANSACTION_STATUS = pq("PQtransactionStatus", INT_OF_POINTER);
  private static final MethodHandle ERROR_MESSAGE = pq("PQerrorMessage", POINTER_OF_POINTER);
  private static final MethodHandle SOCKET = pq("PQsocket", INT_OF_POINTER);
  private static final MethodHandle SETNONBLOCKING =
      pq("PQsetnonblocking", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT));
  private static final MethodHandle ENTER_PIPELINE_MODE = pq("PQenterPipelineMode", INT_OF_POINTER);
  private static final MethodHandle PIPELINE_SYNC = pq("PQpipelineSync", INT_OF_POINTER);
  private static final MethodHandle SEND_PREPARE =
      pq("PQsendPrepare", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_LONG));
  private static final MethodHandle SEND_QUERY_PREPARED =
      pq(
          "PQsendQueryPrepared",
          FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT));
  private static final MethodHandle FLUSH = pq("PQflush", INT_OF_POINTER);
  private static final MethodHandle CONSUME_INPUT = pq("PQconsumeInput", INT_OF_POINTER);
  private static final MethodHandle IS_BUSY = pq("PQisBusy", INT_OF_POINTER);
  private static final MethodHandle GET_RESULT = pq("PQgetResult", POINTER_OF_POINTER);
  private static final MethodHandle CLEAR = pq("PQclear", VOID_OF_POINTER);
  private static final MethodHandle RESULT_STATUS = pq("PQresultStatus", INT_OF_POINTER, ACCESSOR);
  private static final MethodHandle RESULT_ERROR_MESSAGE = pq("PQresultErrorMessage", POINTER_OF_POINTER);
  private static final MethodHandle RESULT_ERROR_FIELD =
      pq("PQresultErrorField", FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_INT));
  private static final MethodHandle NTUPLES = pq("PQntuples", INT_OF_POINTER, ACCESSOR);
  private static final MethodHandle NFIELDS = pq("PQnfields", INT_OF_POINTER, ACCESSOR);
  private static final MethodHandle GETVALUE =
      pq("PQgetvalue", FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_INT), ACCESSOR);
  private static final MethodHandle GETLENGTH = pq("PQgetlength", INT_OF_CELL, ACCESSOR);
  private static final MethodHandle GETISNULL = pq("PQgetisnull", INT_OF_CELL, ACCESSOR);

  private Libpq() {}

  private static MethodHandle pq(String name, FunctionDescriptor descriptor, Linker.Option... options) {
    MemorySegment symbol = PQ.find(name).orElseThrow(() -> new UnsatisfiedLinkError(name));
    return LINKER.downcallHandle(symbol, descriptor, options);
  }

  static AssertionError unexpected(Throwable cause) {
    return new AssertionError("native call threw", cause);
  }

  static String string(long pointer) {
    return pointer == 0 ? "" : MEM.getString(pointer).strip();
  }

  static long connectdb(long conninfo) {
    try {
      return (long) CONNECTDB.invokeExact(conninfo);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static void finish(long conn) {
    try {
      FINISH.invokeExact(conn);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int status(long conn) {
    try {
      return (int) STATUS.invokeExact(conn);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int transactionStatus(long conn) {
    try {
      return (int) TRANSACTION_STATUS.invokeExact(conn);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static String errorMessage(long conn) {
    try {
      return string((long) ERROR_MESSAGE.invokeExact(conn));
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int socket(long conn) {
    try {
      return (int) SOCKET.invokeExact(conn);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int setnonblocking(long conn, int nonblocking) {
    try {
      return (int) SETNONBLOCKING.invokeExact(conn, nonblocking);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int enterPipelineMode(long conn) {
    try {
      return (int) ENTER_PIPELINE_MODE.invokeExact(conn);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int pipelineSync(long conn) {
    try {
      return (int) PIPELINE_SYNC.invokeExact(conn);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int sendPrepare(long conn, long name, long sql, int count, long oids) {
    try {
      return (int) SEND_PREPARE.invokeExact(conn, name, sql, count, oids);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int sendQueryPrepared(long conn, long name, int count, long values, long lengths, long formats) {
    try {
      return (int) SEND_QUERY_PREPARED.invokeExact(conn, name, count, values, lengths, formats, 1);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int flush(long conn) {
    try {
      return (int) FLUSH.invokeExact(conn);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int consumeInput(long conn) {
    try {
      return (int) CONSUME_INPUT.invokeExact(conn);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int isBusy(long conn) {
    try {
      return (int) IS_BUSY.invokeExact(conn);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static long getResult(long conn) {
    try {
      return (long) GET_RESULT.invokeExact(conn);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static void clear(long result) {
    try {
      CLEAR.invokeExact(result);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int resultStatus(long result) {
    try {
      return (int) RESULT_STATUS.invokeExact(result);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static String resultErrorMessage(long result) {
    try {
      return string((long) RESULT_ERROR_MESSAGE.invokeExact(result));
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static String resultSqlState(long result) {
    try {
      return string((long) RESULT_ERROR_FIELD.invokeExact(result, PG_DIAG_SQLSTATE));
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int ntuples(long result) {
    try {
      return (int) NTUPLES.invokeExact(result);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int nfields(long result) {
    try {
      return (int) NFIELDS.invokeExact(result);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static long getvalue(long result, int row, int column) {
    try {
      return (long) GETVALUE.invokeExact(result, row, column);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int getlength(long result, int row, int column) {
    try {
      return (int) GETLENGTH.invokeExact(result, row, column);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }

  static int getisnull(long result, int row, int column) {
    try {
      return (int) GETISNULL.invokeExact(result, row, column);
    } catch (Throwable t) {
      throw unexpected(t);
    }
  }
}
