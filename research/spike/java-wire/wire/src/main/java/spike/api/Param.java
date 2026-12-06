package spike.api;

import java.util.UUID;

public sealed interface Param {

  int INT8_OID = 20;
  int INT4_OID = 23;
  int TEXT_OID = 25;
  int BYTEA_OID = 17;
  int UUID_OID = 2950;

  int oid();

  record Int4(int value) implements Param {
    public int oid() {
      return INT4_OID;
    }
  }

  record Int8(long value) implements Param {
    public int oid() {
      return INT8_OID;
    }
  }

  record Text(String value) implements Param {
    public int oid() {
      return TEXT_OID;
    }
  }

  record Bytea(byte[] value) implements Param {
    public int oid() {
      return BYTEA_OID;
    }
  }

  record Uuid(UUID value) implements Param {
    public int oid() {
      return UUID_OID;
    }
  }

  record Null(int oid) implements Param {}

  static Param int4(int value) {
    return new Int4(value);
  }

  static Param int8(long value) {
    return new Int8(value);
  }

  static Param text(String value) {
    return value == null ? new Null(TEXT_OID) : new Text(value);
  }

  static Param bytea(byte[] value) {
    return value == null ? new Null(BYTEA_OID) : new Bytea(value);
  }

  static Param uuid(UUID value) {
    return value == null ? new Null(UUID_OID) : new Uuid(value);
  }
}
