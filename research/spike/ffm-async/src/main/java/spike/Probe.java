package spike;

import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import jdk.jfr.consumer.RecordingStream;

final class Probe {

  private final Queue<Long> delays = new ConcurrentLinkedQueue<>();
  private final AtomicLong pinned = new AtomicLong();
  private final Thread ticker;
  private RecordingStream recording;

  private Probe() {
    try {
      recording = new RecordingStream();
      recording.enable("jdk.VirtualThreadPinned").withoutThreshold();
      recording.onEvent(
          "jdk.VirtualThreadPinned",
          event -> {
            if (pinned.incrementAndGet() <= 3) {
              System.err.println(event);
            }
          });
      recording.startAsync();
    } catch (Throwable t) {
      System.err.println("JFR is unavailable, pinned count not measured: " + t);
      recording = null;
    }
    ticker = Thread.ofPlatform().daemon().name("starvation-probe").start(this::tick);
  }

  static Probe start() {
    return new Probe();
  }

  String stop() throws InterruptedException {
    ticker.interrupt();
    ticker.join();
    Thread.sleep(200);
    long pinnedCount = -1;
    if (recording != null) {
      recording.stop();
      recording.close();
      pinnedCount = pinned.get();
    }
    long[] sorted = delays.stream().mapToLong(Long::longValue).sorted().toArray();
    return String.format(
        Locale.ROOT,
        ",\"probe_samples\":%d,\"probe_p99_us\":%d,\"probe_max_us\":%d,\"pinned_events\":%d",
        sorted.length, Bench.percentile(sorted, 0.99), Bench.percentile(sorted, 1.0), pinnedCount);
  }

  private void tick() {
    while (true) {
      long requested = System.nanoTime();
      Thread.startVirtualThread(() -> delays.add(System.nanoTime() - requested));
      try {
        Thread.sleep(100);
      } catch (InterruptedException e) {
        return;
      }
    }
  }
}
