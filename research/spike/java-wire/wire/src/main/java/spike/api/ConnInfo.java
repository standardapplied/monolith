package spike.api;

import java.util.HashMap;
import java.util.Map;

public record ConnInfo(String host, int port, String database, String user, String password) {

  /** Parses {@code key=value} pairs separated by whitespace; quoting is not supported. */
  public static ConnInfo parse(String conninfo) {
    Map<String, String> values = new HashMap<>();
    for (String pair : conninfo.trim().split("\\s+")) {
      int equals = pair.indexOf('=');
      if (equals <= 0) {
        throw new IllegalArgumentException("conninfo entry is not key=value: " + pair);
      }
      values.put(pair.substring(0, equals), pair.substring(equals + 1));
    }
    String user = values.getOrDefault("user", "postgres");
    return new ConnInfo(
        values.getOrDefault("host", "localhost"),
        Integer.parseInt(values.getOrDefault("port", "5432")),
        values.getOrDefault("dbname", user),
        user,
        values.get("password"));
  }
}
