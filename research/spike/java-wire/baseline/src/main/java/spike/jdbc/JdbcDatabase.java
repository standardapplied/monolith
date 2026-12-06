package spike.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import spike.api.ConnInfo;
import spike.api.Database;
import spike.api.DbError;
import spike.api.Param;
import spike.api.Result;
import spike.api.Row;
import spike.api.RowMapper;
import spike.api.Session;

/** The baseline: pgjdbc behind HikariCP, called from the same virtual threads. */
public final class JdbcDatabase implements Database {

  private static final Pattern PLACEHOLDER = Pattern.compile("\\$(\\d+)");
  private static final String SET_TENANT = "SELECT set_config('app.tenant', ?, true)";

  private final HikariDataSource dataSource;
  private final ConcurrentHashMap<String, String> translated = new ConcurrentHashMap<>();

  private JdbcDatabase(HikariDataSource dataSource) {
    this.dataSource = dataSource;
  }

  public static Result<Database> open(ConnInfo info, int poolSize) {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(
        "jdbc:postgresql://" + info.host() + ":" + info.port() + "/" + info.database());
    config.setUsername(info.user());
    config.setPassword(info.password());
    config.setMaximumPoolSize(poolSize);
    try {
      return Result.ok(new JdbcDatabase(new HikariDataSource(config)));
    } catch (RuntimeException e) {
      return Result.err(new DbError(DbError.Kind.IO, "", e.toString()));
    }
  }

  @Override
  public String arm() {
    return "jdbc";
  }

  @Override
  public <T> Result<T> run(Function<Session, Result<T>> work) {
    try (Connection connection = dataSource.getConnection()) {
      return work.apply(new JdbcSession(connection));
    } catch (SQLException e) {
      return Result.err(error(e));
    }
  }

  @Override
  public <T> Result<T> transaction(String tenant, Function<Session, Result<T>> work) {
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      try {
        if (tenant != null) {
          try (PreparedStatement statement = connection.prepareStatement(SET_TENANT)) {
            statement.setString(1, tenant);
            statement.execute();
          }
        }
        Result<T> result = work.apply(new JdbcSession(connection));
        if (result.isOk()) {
          connection.commit();
        } else {
          connection.rollback();
        }
        return result;
      } catch (SQLException | RuntimeException e) {
        connection.rollback();
        throw e;
      } finally {
        connection.setAutoCommit(true);
      }
    } catch (SQLException e) {
      return Result.err(error(e));
    }
  }

  @Override
  public void close() {
    dataSource.close();
  }

  private String translate(String sql) {
    return translated.computeIfAbsent(sql, JdbcDatabase::toJdbcPlaceholders);
  }

  private static String toJdbcPlaceholders(String sql) {
    Matcher matcher = PLACEHOLDER.matcher(sql);
    int expected = 1;
    while (matcher.find()) {
      if (Integer.parseInt(matcher.group(1)) != expected++) {
        throw new IllegalArgumentException("placeholders must appear once each, in order: " + sql);
      }
    }
    return matcher.replaceAll("?");
  }

  private static DbError error(SQLException e) {
    String state = e.getSQLState() == null ? "" : e.getSQLState();
    DbError.Kind kind = state.startsWith("08") ? DbError.Kind.IO : DbError.Kind.SERVER;
    return new DbError(kind, state, String.valueOf(e.getMessage()));
  }

  private static void bind(PreparedStatement statement, Param[] params) throws SQLException {
    for (int i = 0; i < params.length; i++) {
      switch (params[i]) {
        case Param.Int4 p -> statement.setInt(i + 1, p.value());
        case Param.Int8 p -> statement.setLong(i + 1, p.value());
        case Param.Text p -> statement.setString(i + 1, p.value());
        case Param.Bytea p -> statement.setBytes(i + 1, p.value());
        case Param.Uuid p -> statement.setObject(i + 1, p.value());
        case Param.Null p -> statement.setNull(i + 1, sqlType(p.oid()));
      }
    }
  }

  private static int sqlType(int oid) {
    return switch (oid) {
      case Param.INT4_OID -> Types.INTEGER;
      case Param.INT8_OID -> Types.BIGINT;
      case Param.TEXT_OID -> Types.VARCHAR;
      case Param.BYTEA_OID -> Types.BINARY;
      default -> Types.OTHER;
    };
  }

  private final class JdbcSession implements Session {

    private final Connection connection;

    JdbcSession(Connection connection) {
      this.connection = connection;
    }

    @Override
    public <T> Result<List<T>> query(String sql, RowMapper<T> mapper, Param... params) {
      List<T> rows = new ArrayList<>();
      try (PreparedStatement statement = connection.prepareStatement(translate(sql))) {
        collect(statement, params, mapper, rows);
        return Result.ok(rows);
      } catch (SQLException e) {
        return Result.err(error(e));
      }
    }

    @Override
    public <T> Result<T> one(String sql, RowMapper<T> mapper, Param... params) {
      return query(sql, mapper, params)
          .flatMap(
              rows ->
                  rows.size() == 1
                      ? Result.ok(rows.getFirst())
                      : Result.err(DbError.client("expected one row, got " + rows.size())));
    }

    @Override
    public <T> Result<List<T>> queryMany(
        String sql, RowMapper<T> mapper, List<Param[]> parameterSets) {
      List<T> rows = new ArrayList<>(parameterSets.size());
      try (PreparedStatement statement = connection.prepareStatement(translate(sql))) {
        for (Param[] params : parameterSets) {
          collect(statement, params, mapper, rows);
        }
        return Result.ok(rows);
      } catch (SQLException e) {
        return Result.err(error(e));
      }
    }

    @Override
    public Result<Long> execute(String sql, Param... params) {
      try (PreparedStatement statement = connection.prepareStatement(translate(sql))) {
        bind(statement, params);
        return Result.ok((long) statement.executeUpdate());
      } catch (SQLException e) {
        return Result.err(error(e));
      }
    }

    private static <T> void collect(
        PreparedStatement statement, Param[] params, RowMapper<T> mapper, List<T> rows)
        throws SQLException {
      bind(statement, params);
      try (ResultSet results = statement.executeQuery()) {
        JdbcRow row = new JdbcRow(results);
        while (results.next()) {
          rows.add(mapper.map(row));
        }
      }
    }
  }

  private record JdbcRow(ResultSet results) implements Row {

    @Override
    public boolean isNull(int column) {
      try {
        return results.getObject(column + 1) == null;
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public int getInt(int column) {
      try {
        return results.getInt(column + 1);
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public long getLong(int column) {
      try {
        return results.getLong(column + 1);
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public String getString(int column) {
      try {
        return results.getString(column + 1);
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public byte[] getBytes(int column) {
      try {
        return results.getBytes(column + 1);
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public UUID getUuid(int column) {
      try {
        return results.getObject(column + 1, UUID.class);
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      }
    }
  }
}
