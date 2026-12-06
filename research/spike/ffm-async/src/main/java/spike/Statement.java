package spike;

import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.concurrent.atomic.AtomicInteger;

final class Statement {

  private static final AtomicInteger IDS = new AtomicInteger();

  final int id;
  final String sql;
  final int[] oids;
  final long namePointer;
  final long sqlPointer;
  final long oidsPointer;

  private Statement(String sql, int[] oids) {
    this.id = IDS.getAndIncrement();
    this.sql = sql;
    this.oids = oids;
    Arena arena = Arena.global();
    this.namePointer = arena.allocateFrom("s" + id).address();
    this.sqlPointer = arena.allocateFrom(sql).address();
    MemorySegment types = arena.allocate(JAVA_INT, Math.max(1, oids.length));
    MemorySegment.copy(oids, 0, types, JAVA_INT, 0, oids.length);
    this.oidsPointer = types.address();
  }

  static Statement of(String sql, int... oids) {
    return new Statement(sql, oids.clone());
  }
}
