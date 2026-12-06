package spike.api;

public record DbError(Kind kind, String sqlState, String message) {

  public enum Kind {
    SERVER,
    IO,
    PROTOCOL,
    CLIENT
  }

  public static DbError client(String message) {
    return new DbError(Kind.CLIENT, "", message);
  }
}
