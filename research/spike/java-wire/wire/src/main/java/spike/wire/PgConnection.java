package spike.wire;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import spike.api.ConnInfo;
import spike.api.DbError;
import spike.api.Param;
import spike.api.Result;
import spike.api.Row;
import spike.api.RowMapper;
import spike.api.Session;

/**
 * One PostgreSQL connection speaking protocol 3.0 with blocking I/O. Not thread-safe: one thread
 * owns the connection from the first write of an exchange to its last ReadyForQuery.
 */
public final class PgConnection implements Session, AutoCloseable {

  private static final int PROTOCOL_3_0 = 196608;
  private static final int MAX_MESSAGE_BYTES = 256 << 20;
  private static final int INITIAL_BUFFER_BYTES = 16 << 10;
  private static final int MAX_PARAMS = Short.MAX_VALUE;
  private static final int MAX_PIPELINED = 10_000;
  private static final int AUTH_OK = 0;
  private static final int AUTH_SASL = 10;
  private static final int AUTH_SASL_CONTINUE = 11;
  private static final int AUTH_SASL_FINAL = 12;
  private static final int[] NO_OIDS = {};
  private static final Param[] NO_PARAMS = {};
  private static final String BEGIN = "BEGIN";
  private static final String SET_TENANT = "SELECT set_config('app.tenant', $1, true)";
  private static final SecureRandom NONCES = new SecureRandom();

  private record Prepared(byte[] name, int[] paramOids, int[] columnOids) {}

  private static final class Failure extends Exception {
    private static final long serialVersionUID = 1L;
    private final transient DbError error;

    Failure(DbError error) {
      super(error.message(), null, false, false);
      this.error = error;
    }
  }

  private final SocketChannel channel;
  private final Map<String, Prepared> statements = new HashMap<>();
  private final Map<String, String> serverParameters = new HashMap<>();
  private final WireRow row = new WireRow();
  private final ArrayList<Object> single = new ArrayList<>(1);
  private final Prepared[] prefixStatements = new Prepared[2];
  private final Param[][] prefixParams = new Param[2][];
  private ByteBuffer in = ByteBuffer.allocateDirect(INITIAL_BUFFER_BYTES);
  private ByteBuffer out = ByteBuffer.allocateDirect(INITIAL_BUFFER_BYTES);
  private int readPos;
  private int readLimit;
  private int bodyStart;
  private int messageEnd;
  private int prefixCount;
  private int statementCounter;
  private int backendPid;
  private int backendSecret;
  private long affectedRows;
  private byte transactionStatus = 'I';
  private boolean broken;

  private PgConnection(SocketChannel channel) {
    this.channel = channel;
  }

  public static Result<PgConnection> connect(ConnInfo info) {
    SocketChannel channel = null;
    try {
      channel = SocketChannel.open();
      channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
      channel.connect(new InetSocketAddress(info.host(), info.port()));
      PgConnection connection = new PgConnection(channel);
      DbError error = connection.startup(info);
      if (error == null) {
        return Result.ok(connection);
      }
      channel.close();
      return Result.err(error);
    } catch (IOException e) {
      closeQuietly(channel);
      return Result.err(ioError(e));
    }
  }

  public boolean isBroken() {
    return broken;
  }

  public char transactionStatus() {
    return (char) transactionStatus;
  }

  public int backendPid() {
    return backendPid;
  }

  public int backendSecret() {
    return backendSecret;
  }

  public String serverParameter(String name) {
    return serverParameters.get(name);
  }

  @Override
  public <T> Result<List<T>> query(String sql, RowMapper<T> mapper, Param... params) {
    ArrayList<T> rows = new ArrayList<>();
    DbError error = exchange(sql, mapper, rows, params, null);
    return error == null ? Result.ok(rows) : Result.err(error);
  }

  @Override
  @SuppressWarnings("unchecked")
  public <T> Result<T> one(String sql, RowMapper<T> mapper, Param... params) {
    ArrayList<T> rows = (ArrayList<T>) single;
    rows.clear();
    DbError error = exchange(sql, mapper, rows, params, null);
    if (error != null) {
      return Result.err(error);
    }
    if (rows.size() != 1) {
      return Result.err(DbError.client("expected one row, got " + rows.size()));
    }
    T value = rows.getFirst();
    rows.clear();
    return Result.ok(value);
  }

  @Override
  public <T> Result<List<T>> queryMany(
      String sql, RowMapper<T> mapper, List<Param[]> parameterSets) {
    ArrayList<T> rows = new ArrayList<>(parameterSets.size());
    DbError error = exchange(sql, mapper, rows, null, parameterSets);
    return error == null ? Result.ok(rows) : Result.err(error);
  }

  @Override
  public Result<Long> execute(String sql, Param... params) {
    DbError error = exchange(sql, null, null, params, null);
    return error == null ? Result.ok(affectedRows) : Result.err(error);
  }

  /**
   * Queues every parameter set as its own Bind/Execute/Sync before reading anything, so each set
   * succeeds or fails alone.
   */
  public <T> List<Result<List<T>>> queryIndependently(
      String sql, RowMapper<T> mapper, List<Param[]> parameterSets) {
    List<Result<List<T>>> results = new ArrayList<>(parameterSets.size());
    if (broken || parameterSets.size() > MAX_PIPELINED) {
      DbError refusal = broken ? brokenError() : tooDeep();
      parameterSets.forEach(_ -> results.add(Result.err(refusal)));
      return results;
    }
    try {
      Prepared statement = parameterSets.isEmpty() ? null : prepared(sql, parameterSets.getFirst());
      for (Param[] set : parameterSets) {
        requireMatch(statement, set);
      }
      int skip = writePrefix();
      for (Param[] set : parameterSets) {
        writeBindExecute(statement, set);
        writeSync();
      }
      flush();
      for (int i = 0; i < parameterSets.size(); i++) {
        ArrayList<T> rows = new ArrayList<>();
        DbError error = readResponses(i == 0 ? skip : 0, statement.columnOids(), mapper, rows);
        results.add(error == null ? Result.ok(rows) : Result.err(error));
      }
    } catch (Failure e) {
      results.add(Result.err(e.error));
    } catch (IOException e) {
      results.add(Result.err(fail(e)));
    }
    return results;
  }

  DbError begin(String tenant) {
    try {
      prefixCount = 0;
      prefixStatements[prefixCount] = prepared(BEGIN, NO_PARAMS);
      prefixParams[prefixCount++] = NO_PARAMS;
      if (tenant != null) {
        Param[] params = {Param.text(tenant)};
        prefixStatements[prefixCount] = prepared(SET_TENANT, params);
        prefixParams[prefixCount++] = params;
      }
      return null;
    } catch (Failure e) {
      prefixCount = 0;
      return e.error;
    } catch (IOException e) {
      return fail(e);
    }
  }

  DbError commit() {
    if (prefixCount > 0) {
      prefixCount = 0;
      return null;
    }
    if (transactionStatus != 'T') {
      rollback();
      return DbError.client("transaction was not open at commit; rolled back");
    }
    return exchange("COMMIT", null, null, NO_PARAMS, null);
  }

  void rollback() {
    if (prefixCount > 0) {
      prefixCount = 0;
    } else if (!broken && transactionStatus != 'I') {
      exchange("ROLLBACK", null, null, NO_PARAMS, null);
    }
  }

  @Override
  public void close() {
    if (channel.isOpen() && !broken) {
      try {
        out.clear();
        end(begin('X'));
        flush();
      } catch (IOException e) {
        broken = true;
      }
    }
    closeQuietly(channel);
  }

  private <T> DbError exchange(
      String sql, RowMapper<T> mapper, ArrayList<T> sink, Param[] params, List<Param[]> sets) {
    if (broken) {
      return brokenError();
    }
    if (sets != null && sets.isEmpty()) {
      return null;
    }
    if (sets != null && sets.size() > MAX_PIPELINED) {
      return tooDeep();
    }
    try {
      Prepared statement = prepared(sql, sets == null ? params : sets.getFirst());
      if (sets != null) {
        for (Param[] set : sets) {
          requireMatch(statement, set);
        }
      }
      int skip = writePrefix();
      if (sets == null) {
        writeBindExecute(statement, params);
      } else {
        for (Param[] set : sets) {
          writeBindExecute(statement, set);
        }
      }
      writeSync();
      flush();
      return readResponses(skip, statement.columnOids(), mapper, sink);
    } catch (Failure e) {
      return e.error;
    } catch (IOException e) {
      return fail(e);
    } catch (RuntimeException e) {
      broken = true;
      closeQuietly(channel);
      throw e;
    }
  }

  private DbError startup(ConnInfo info) throws IOException {
    if (hasNul(info.user()) || hasNul(info.database())) {
      return DbError.client("user and database must not contain a NUL character");
    }
    out.putInt(0).putInt(PROTOCOL_3_0);
    putCString("user");
    putCString(info.user());
    putCString("database");
    putCString(info.database());
    putCString("client_encoding");
    putCString("UTF8");
    reserve(1);
    out.put((byte) 0);
    out.putInt(0, out.position());
    flush();
    Scram scram = null;
    while (true) {
      byte type = readMessage();
      switch (type) {
        case 'R' -> {
          int code = intAt(bodyStart);
          if (code == AUTH_OK) {
            if (scram != null && !scram.verified()) {
              throw new ProtocolException("server skipped the SCRAM server signature");
            }
          } else if (code == AUTH_SASL) {
            if (info.password() == null || info.password().isEmpty()) {
              return DbError.client("server requires a password and conninfo has none");
            }
            if (!offersScram()) {
              return DbError.client("server does not offer " + Scram.MECHANISM);
            }
            byte[] nonce = new byte[18];
            NONCES.nextBytes(nonce);
            scram = new Scram("", info.password(), Base64.getEncoder().encodeToString(nonce));
            byte[] first = scram.clientFirst();
            int at = begin('p');
            putCString(Scram.MECHANISM);
            reserve(4 + first.length);
            out.putInt(first.length).put(first);
            end(at);
            flush();
          } else if (code == AUTH_SASL_CONTINUE && scram != null) {
            byte[] last = scram.clientFinal(bodyText(bodyStart + 4));
            int at = begin('p');
            reserve(last.length);
            out.put(last);
            end(at);
            flush();
          } else if (code == AUTH_SASL_FINAL && scram != null) {
            scram.verifyServerFinal(bodyText(bodyStart + 4));
          } else {
            return DbError.client("unsupported authentication request " + code);
          }
        }
        case 'K' -> {
          backendPid = intAt(bodyStart);
          backendSecret = intAt(bodyStart + 4);
        }
        case 'E' -> {
          return serverError();
        }
        case 'Z' -> {
          transactionStatus = byteAt(bodyStart);
          return null;
        }
        default -> asynchronous(type);
      }
    }
  }

  private boolean offersScram() throws ProtocolException {
    int position = bodyStart + 4;
    while (position < messageEnd && in.get(position) != 0) {
      int end = cStringEnd(position);
      if (text(position, end - position).equals(Scram.MECHANISM)) {
        return true;
      }
      position = end + 1;
    }
    return false;
  }

  private Prepared prepared(String sql, Param[] params) throws IOException, Failure {
    Prepared statement = statements.get(sql);
    if (statement == null) {
      statement = prepare(sql, params);
      statements.put(sql, statement);
    }
    requireMatch(statement, params);
    return statement;
  }

  private static void requireMatch(Prepared statement, Param[] params) throws Failure {
    int[] oids = statement.paramOids();
    if (oids.length != params.length) {
      throw new Failure(
          DbError.client("statement takes " + oids.length + " parameters, got " + params.length));
    }
    for (int i = 0; i < oids.length; i++) {
      if (oids[i] != params[i].oid()) {
        throw new Failure(
            DbError.client(
                "parameter " + (i + 1) + " was prepared as type " + oids[i] + ", got "
                    + params[i].oid()));
      }
    }
  }

  private Prepared prepare(String sql, Param[] params) throws IOException, Failure {
    if (hasNul(sql)) {
      throw new Failure(DbError.client("SQL must not contain a NUL character"));
    }
    if (params.length > MAX_PARAMS) {
      throw new Failure(DbError.client("too many parameters: " + params.length));
    }
    byte[] name = ("s" + statementCounter++).getBytes(US_ASCII);
    int[] sentOids = new int[params.length];
    int at = begin('P');
    putName(name);
    putCString(sql);
    reserve(2 + 4 * params.length);
    out.putShort((short) params.length);
    for (int i = 0; i < params.length; i++) {
      sentOids[i] = params[i].oid();
      out.putInt(sentOids[i]);
    }
    end(at);
    writeDescribeOrClose('D', name);
    writeSync();
    flush();
    int[] paramOids = null;
    int[] columnOids = NO_OIDS;
    DbError failure = null;
    while (true) {
      byte type = readAfter(failure);
      switch (type) {
        case '1', 'n' -> {}
        case 't' -> paramOids = parameterDescription();
        case 'T' -> columnOids = rowDescription();
        case 'E' -> failure = serverError();
        case 'Z' -> {
          transactionStatus = byteAt(bodyStart);
          if (failure != null) {
            throw new Failure(failure);
          }
          if (paramOids == null) {
            throw new ProtocolException("Describe returned no ParameterDescription");
          }
          if (!Arrays.equals(paramOids, sentOids)) {
            closeStatement(name);
            throw new Failure(
                DbError.client(
                    "statement takes " + paramOids.length + " parameters with types "
                        + Arrays.toString(paramOids) + ", got "
                        + Arrays.toString(sentOids)));
          }
          return new Prepared(name, sentOids, columnOids);
        }
        default -> asynchronous(type);
      }
    }
  }

  private void closeStatement(byte[] name) throws IOException, Failure {
    writeDescribeOrClose('C', name);
    writeSync();
    flush();
    DbError error = readResponses(0, NO_OIDS, null, null);
    if (error != null) {
      throw new ProtocolException("closing a statement failed: " + error.message());
    }
  }

  private int[] parameterDescription() throws ProtocolException {
    int count = shortAt(bodyStart);
    int[] oids = new int[count];
    for (int i = 0; i < count; i++) {
      oids[i] = intAt(bodyStart + 2 + 4 * i);
    }
    return oids;
  }

  private int[] rowDescription() throws ProtocolException {
    int count = shortAt(bodyStart);
    int[] oids = new int[count];
    int position = bodyStart + 2;
    for (int i = 0; i < count; i++) {
      position = cStringEnd(position) + 1;
      oids[i] = intAt(position + 6);
      position += 18;
    }
    return oids;
  }

  private int writePrefix() throws IOException {
    int count = prefixCount;
    for (int i = 0; i < count; i++) {
      writeBindExecute(prefixStatements[i], prefixParams[i]);
    }
    prefixCount = 0;
    return count;
  }

  private void writeBindExecute(Prepared statement, Param[] params) throws IOException {
    int at = begin('B');
    reserve(statement.name().length + 8);
    out.put((byte) 0).put(statement.name()).put((byte) 0);
    out.putShort((short) 1).putShort((short) 1).putShort((short) params.length);
    for (Param param : params) {
      writeParam(param);
    }
    reserve(4 + 10);
    out.putShort((short) 1).putShort((short) 1);
    end(at);
    out.put((byte) 'E').putInt(9).put((byte) 0).putInt(0);
  }

  private void writeParam(Param param) {
    switch (param) {
      case Param.Int4 p -> {
        reserve(8);
        out.putInt(4).putInt(p.value());
      }
      case Param.Int8 p -> {
        reserve(12);
        out.putInt(8).putLong(p.value());
      }
      case Param.Text p -> putLengthPrefixed(p.value().getBytes(UTF_8));
      case Param.Bytea p -> putLengthPrefixed(p.value());
      case Param.Uuid p -> {
        reserve(20);
        out.putInt(16)
            .putLong(p.value().getMostSignificantBits())
            .putLong(p.value().getLeastSignificantBits());
      }
      case Param.Null p -> {
        reserve(4);
        out.putInt(-1);
      }
    }
  }

  private void writeDescribeOrClose(char type, byte[] name) {
    int at = begin(type);
    reserve(1);
    out.put((byte) 'S');
    putName(name);
    end(at);
  }

  private void writeSync() {
    end(begin('S'));
  }

  private <T> DbError readResponses(
      int skip, int[] columnOids, RowMapper<T> mapper, ArrayList<T> sink)
      throws IOException, Failure {
    DbError failure = null;
    int completed = 0;
    while (true) {
      byte type = readAfter(failure);
      switch (type) {
        case '2', '3', 's' -> {}
        case 'D' -> {
          if (failure == null && completed >= skip && mapper != null) {
            row.bind(columnOids);
            try {
              sink.add(mapper.map(row));
            } catch (RuntimeException e) {
              failure = DbError.client("row mapping failed: " + e);
            }
          }
        }
        case 'C' -> {
          completed++;
          affectedRows = commandRows();
        }
        case 'I' -> completed++;
        case 'E' -> {
          DbError error = serverError();
          failure = failure == null ? error : failure;
        }
        case 'Z' -> {
          transactionStatus = byteAt(bodyStart);
          return failure;
        }
        default -> asynchronous(type);
      }
    }
  }

  /** A FATAL error is followed by the server closing the socket: report the error, not the EOF. */
  private byte readAfter(DbError failure) throws IOException, Failure {
    try {
      return readMessage();
    } catch (EOFException e) {
      if (failure == null) {
        throw e;
      }
      broken = true;
      closeQuietly(channel);
      throw new Failure(failure);
    }
  }

  private void asynchronous(byte type) throws ProtocolException {
    switch (type) {
      case 'N', 'A' -> {}
      case 'S' -> {
        int nameEnd = cStringEnd(bodyStart);
        int valueEnd = cStringEnd(nameEnd + 1);
        serverParameters.put(
            text(bodyStart, nameEnd - bodyStart), text(nameEnd + 1, valueEnd - nameEnd - 1));
      }
      default -> throw new ProtocolException("unexpected message type " + (type & 0xFF));
    }
  }

  private long commandRows() {
    long rows = 0;
    long scale = 1;
    for (int i = messageEnd - 2; i >= bodyStart; i--) {
      int digit = in.get(i) - '0';
      if (digit < 0 || digit > 9 || scale > 1_000_000_000_000_000L) {
        break;
      }
      rows += digit * scale;
      scale *= 10;
    }
    return rows;
  }

  private DbError serverError() throws ProtocolException {
    String sqlState = "";
    String message = "";
    int position = bodyStart;
    while (position < messageEnd && in.get(position) != 0) {
      byte field = in.get(position);
      int end = cStringEnd(position + 1);
      if (field == 'C') {
        sqlState = text(position + 1, end - position - 1);
      } else if (field == 'M') {
        message = text(position + 1, end - position - 1);
      }
      position = end + 1;
    }
    return new DbError(DbError.Kind.SERVER, sqlState, message);
  }

  private byte readMessage() throws IOException {
    readPos = messageEnd;
    fill(5);
    byte type = in.get(readPos);
    int length = in.getInt(readPos + 1);
    if (length < 4 || length > MAX_MESSAGE_BYTES) {
      throw new ProtocolException("message length out of range: " + length);
    }
    fill(1 + length);
    bodyStart = readPos + 5;
    messageEnd = readPos + 1 + length;
    return type;
  }

  private void fill(int needed) throws IOException {
    if (readLimit - readPos >= needed) {
      return;
    }
    if (readPos + needed > in.capacity()) {
      in.limit(readLimit).position(readPos);
      in.compact();
      readLimit -= readPos;
      readPos = 0;
      messageEnd = 0;
    }
    in.limit(in.capacity()).position(readLimit);
    while (in.position() - readPos < needed) {
      if (!in.hasRemaining()) {
        int doubled = (int) Math.min(2L * in.capacity(), MAX_MESSAGE_BYTES + 5L);
        in = ByteBuffer.allocateDirect(doubled).put(in.flip());
      }
      if (channel.read(in) < 0) {
        throw new EOFException("server closed the connection");
      }
    }
    readLimit = in.position();
  }

  private void flush() throws IOException {
    out.flip();
    while (out.hasRemaining()) {
      channel.write(out);
    }
    out.clear();
  }

  private int begin(char type) {
    reserve(5);
    out.put((byte) type);
    int lengthAt = out.position();
    out.putInt(0);
    return lengthAt;
  }

  private void end(int lengthAt) {
    out.putInt(lengthAt, out.position() - lengthAt);
  }

  private void reserve(int bytes) {
    if (out.remaining() < bytes) {
      out.flip();
      out = ByteBuffer.allocateDirect(Math.max(out.limit() + bytes, 2 * out.capacity())).put(out);
    }
  }

  private void putCString(String value) {
    byte[] bytes = value.getBytes(UTF_8);
    reserve(bytes.length + 1);
    out.put(bytes).put((byte) 0);
  }

  private void putName(byte[] name) {
    reserve(name.length + 1);
    out.put(name).put((byte) 0);
  }

  private void putLengthPrefixed(byte[] bytes) {
    reserve(4 + bytes.length);
    out.putInt(bytes.length).put(bytes);
  }

  private void require(int position, int length) throws ProtocolException {
    if (position < bodyStart || length < 0 || position > messageEnd - length) {
      throw new ProtocolException("message field runs past the end of the message");
    }
  }

  private byte byteAt(int position) throws ProtocolException {
    require(position, 1);
    return in.get(position);
  }

  private int shortAt(int position) throws ProtocolException {
    require(position, 2);
    return in.getShort(position) & 0xFFFF;
  }

  private int intAt(int position) throws ProtocolException {
    require(position, 4);
    return in.getInt(position);
  }

  private int cStringEnd(int position) throws ProtocolException {
    require(position, 0);
    for (int i = position; i < messageEnd; i++) {
      if (in.get(i) == 0) {
        return i;
      }
    }
    throw new ProtocolException("string is not terminated inside the message");
  }

  private String bodyText(int position) throws ProtocolException {
    require(position, 0);
    return text(position, messageEnd - position);
  }

  private String text(int position, int length) {
    byte[] bytes = new byte[length];
    in.get(position, bytes);
    return new String(bytes, UTF_8);
  }

  private DbError fail(IOException e) {
    broken = true;
    closeQuietly(channel);
    return ioError(e);
  }

  private static DbError ioError(IOException e) {
    DbError.Kind kind =
        e instanceof ProtocolException ? DbError.Kind.PROTOCOL : DbError.Kind.IO;
    return new DbError(kind, "", e.toString());
  }

  private static DbError brokenError() {
    return new DbError(DbError.Kind.IO, "", "connection is closed after an earlier failure");
  }

  /** Writes block once both socket buffers fill while nothing reads, so depth is bounded. */
  private static DbError tooDeep() {
    return DbError.client("at most " + MAX_PIPELINED + " statements may be pipelined at once");
  }

  private static boolean hasNul(String value) {
    return value.indexOf('\0') >= 0;
  }

  private static void closeQuietly(SocketChannel channel) {
    try {
      if (channel != null) {
        channel.close();
      }
    } catch (IOException _) {
      return;
    }
  }

  private final class WireRow implements Row {

    private int[] oids = NO_OIDS;
    private int[] offsets = new int[8];
    private int[] lengths = new int[8];
    private byte[] scratch = new byte[256];

    void bind(int[] columnOids) throws ProtocolException {
      int count = shortAt(bodyStart);
      if (count != columnOids.length) {
        throw new ProtocolException(
            "row has " + count + " columns, statement describes " + columnOids.length);
      }
      if (count > offsets.length) {
        offsets = new int[count];
        lengths = new int[count];
      }
      int position = bodyStart + 2;
      for (int i = 0; i < count; i++) {
        int length = intAt(position);
        position += 4;
        if (length < -1) {
          throw new ProtocolException("negative column length " + length);
        }
        offsets[i] = position;
        lengths[i] = length;
        if (length > 0) {
          require(position, length);
          position += length;
        }
      }
      if (position != messageEnd) {
        throw new ProtocolException("row has trailing bytes");
      }
      oids = columnOids;
    }

    @Override
    public boolean isNull(int column) {
      return lengths[Objects.checkIndex(column, oids.length)] < 0;
    }

    @Override
    public int getInt(int column) {
      return in.getInt(fixed(column, Param.INT4_OID, 4));
    }

    @Override
    public long getLong(int column) {
      return in.getLong(fixed(column, Param.INT8_OID, 8));
    }

    @Override
    public UUID getUuid(int column) {
      int offset = fixed(column, Param.UUID_OID, 16);
      return new UUID(in.getLong(offset), in.getLong(offset + 8));
    }

    @Override
    public byte[] getBytes(int column) {
      int offset = fixed(column, Param.BYTEA_OID, -1);
      byte[] value = new byte[lengths[column]];
      in.get(offset, value);
      return value;
    }

    @Override
    public String getString(int column) {
      int oid = oids[Objects.checkIndex(column, oids.length)];
      if (oid != Param.TEXT_OID && oid != 1043 && oid != 1042 && oid != 19) {
        throw new IllegalStateException("column " + column + " has type " + oid + ", not text");
      }
      int length = lengths[column];
      if (length < 0) {
        throw new IllegalStateException("column " + column + " is NULL");
      }
      if (length > scratch.length) {
        scratch = new byte[Math.max(length, 2 * scratch.length)];
      }
      in.get(offsets[column], scratch, 0, length);
      return new String(scratch, 0, length, UTF_8);
    }

    private int fixed(int column, int expectedOid, int expectedLength) {
      int oid = oids[Objects.checkIndex(column, oids.length)];
      if (oid != expectedOid) {
        throw new IllegalStateException(
            "column " + column + " has type " + oid + ", not " + expectedOid);
      }
      int length = lengths[column];
      if (length < 0) {
        throw new IllegalStateException("column " + column + " is NULL");
      }
      if (expectedLength >= 0 && length != expectedLength) {
        throw new IllegalStateException(
            "column " + column + " is " + length + " bytes, expected " + expectedLength);
      }
      return offsets[column];
    }
  }
}
