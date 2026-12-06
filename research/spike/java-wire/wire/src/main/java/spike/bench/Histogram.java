package spike.bench;

import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicLong;

/** Log-linear latency histogram: 128 buckets per power of two, so under 0.8% relative error. */
final class Histogram {

  private static final int SUB_BITS = 7;
  private static final int SUB_COUNT = 1 << SUB_BITS;

  private final AtomicLongArray counts = new AtomicLongArray((64 - SUB_BITS + 1) * SUB_COUNT);
  private final AtomicLong max = new AtomicLong();

  void record(long nanos) {
    long value = Math.max(nanos, 0);
    counts.incrementAndGet(index(value));
    max.accumulateAndGet(value, Math::max);
  }

  long count() {
    long total = 0;
    for (int i = 0; i < counts.length(); i++) {
      total += counts.get(i);
    }
    return total;
  }

  long maxNanos() {
    return max.get();
  }

  long percentileNanos(double percentile) {
    long total = count();
    if (total == 0) {
      return 0;
    }
    long rank = Math.max(1, (long) Math.ceil(percentile / 100.0 * total));
    long seen = 0;
    for (int i = 0; i < counts.length(); i++) {
      seen += counts.get(i);
      if (seen >= rank) {
        return Math.min(upperBound(i), max.get());
      }
    }
    return max.get();
  }

  static int index(long value) {
    if (value < SUB_COUNT) {
      return (int) value;
    }
    int shift = 63 - Long.numberOfLeadingZeros(value) - SUB_BITS;
    return (shift + 1) * SUB_COUNT + (int) ((value >>> shift) - SUB_COUNT);
  }

  static long upperBound(int index) {
    if (index < SUB_COUNT) {
      return index;
    }
    int shift = index / SUB_COUNT - 1;
    long base = (long) (SUB_COUNT + index % SUB_COUNT) << shift;
    return base + (1L << shift) - 1;
  }
}
