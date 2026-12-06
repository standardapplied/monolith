package spike;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static spike.Libpq.INT_BE;
import static spike.Libpq.LONG_BE;
import static spike.Libpq.MEM;

import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

final class Rows {

  private long result;
  private int count;
  private int columns;

  void bind(long result) {
    this.result = result;
    this.count = result == 0 ? 0 : Libpq.ntuples(result);
    this.columns = result == 0 ? 0 : Libpq.nfields(result);
  }

  int count() {
    return count;
  }

  boolean isNull(int row, int column) {
    check(row, column);
    return Libpq.getisnull(result, row, column) != 0;
  }

  int int4(int row, int column) {
    return MEM.get(INT_BE, fixed(row, column, 4));
  }

  long int8(int row, int column) {
    return MEM.get(LONG_BE, fixed(row, column, 8));
  }

  UUID uuid(int row, int column) {
    long address = fixed(row, column, 16);
    return new UUID(MEM.get(LONG_BE, address), MEM.get(LONG_BE, address + 8));
  }

  byte[] bytes(int row, int column) {
    check(row, column);
    byte[] value = new byte[Libpq.getlength(result, row, column)];
    MemorySegment.copy(MEM, JAVA_BYTE, Libpq.getvalue(result, row, column), value, 0, value.length);
    return value;
  }

  String text(int row, int column) {
    return new String(bytes(row, column), StandardCharsets.UTF_8);
  }

  private long fixed(int row, int column, int expected) {
    check(row, column);
    int length = Libpq.getlength(result, row, column);
    if (length != expected) {
      throw new IllegalStateException(
          "expected " + expected + " bytes at row " + row + " column " + column + ", got " + length);
    }
    return Libpq.getvalue(result, row, column);
  }

  private void check(int row, int column) {
    if (result == 0) {
      throw new IllegalStateException("rows are only readable inside the mapper");
    }
    if (row < 0 || row >= count) {
      throw new IndexOutOfBoundsException("row " + row + " of " + count);
    }
    if (column < 0 || column >= columns) {
      throw new IndexOutOfBoundsException("column " + column + " of " + columns);
    }
  }
}
