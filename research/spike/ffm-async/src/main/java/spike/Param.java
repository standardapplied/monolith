package spike;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static spike.Libpq.INT_BE;
import static spike.Libpq.LONG_BE;
import static spike.Libpq.MEM;

import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

sealed interface Param {

  int OID_BYTEA = 17;
  int OID_INT8 = 20;
  int OID_INT4 = 23;
  int OID_TEXT = 25;
  int OID_UUID = 2950;

  int oid();

  int length();

  void write(long address);

  static Param int4(int value) {
    return new Int4(value);
  }

  static Param int8(long value) {
    return new Int8(value);
  }

  static Param text(String value) {
    return new Bytes(OID_TEXT, value.getBytes(StandardCharsets.UTF_8));
  }

  static Param bytea(byte[] value) {
    return new Bytes(OID_BYTEA, value);
  }

  static Param uuid(UUID value) {
    return new Uuid(value);
  }

  record Int4(int value) implements Param {
    public int oid() {
      return OID_INT4;
    }

    public int length() {
      return 4;
    }

    public void write(long address) {
      MEM.set(INT_BE, address, value);
    }
  }

  record Int8(long value) implements Param {
    public int oid() {
      return OID_INT8;
    }

    public int length() {
      return 8;
    }

    public void write(long address) {
      MEM.set(LONG_BE, address, value);
    }
  }

  record Uuid(UUID value) implements Param {
    public int oid() {
      return OID_UUID;
    }

    public int length() {
      return 16;
    }

    public void write(long address) {
      MEM.set(LONG_BE, address, value.getMostSignificantBits());
      MEM.set(LONG_BE, address + 8, value.getLeastSignificantBits());
    }
  }

  record Bytes(int oid, byte[] value) implements Param {
    public int length() {
      return value.length;
    }

    public void write(long address) {
      MemorySegment.copy(value, 0, MEM, JAVA_BYTE, address, value.length);
    }
  }
}
