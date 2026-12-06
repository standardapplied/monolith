package spike.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import spike.api.ConnInfo;
import spike.api.Database;
import spike.api.Result;
import spike.wire.WireDatabase;

public final class Bench {

  private static final Set<String> SWITCHES = Set.of("--setup", "--check", "--probe", "--ping");
  private static final long SEED = 20261122;
  private static final long PROBE_INTERVAL_NANOS = 100_000_000;
  private static final String PINNED_EVENT = "jdk.VirtualThreadPinned";

  private Bench() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> options = parse(args);
    ConnInfo info = ConnInfo.parse(required(options, "--conninfo"));
    int pool = Integer.parseInt(options.getOrDefault("--pool", "16"));
    String arm = options.getOrDefault("--arm", "java-wire");
    FieldCrypto crypto = FieldCrypto.fromEnvironment();
    Result<Database> opened = open(arm, info, options.containsKey("--ping") ? 1 : pool);
    if (!(opened instanceof Result.Ok<Database> ok)) {
      System.err.println("cannot open the database: " + opened);
      System.exit(2);
      return;
    }
    try (Database database = ok.value()) {
      boolean success;
      if (options.containsKey("--ping")) {
        success = Workloads.point(database, 1).isOk();
        System.out.println("{\"arm\":\"" + arm + "\",\"ping\":" + success + "}");
      } else if (options.containsKey("--setup")) {
        Result<Long> setup = Workloads.setup(database);
        System.err.println("setup: " + setup);
        success = setup.isOk();
      } else if (options.containsKey("--check")) {
        success = Checks.run(database, crypto, info);
        System.out.println(success ? "CHECK OK" : "CHECK FAILED");
      } else {
        load(options, database, crypto, pool);
        success = true;
      }
      if (!success) {
        System.exit(1);
      }
    }
  }

  private static void load(
      Map<String, String> options, Database database, FieldCrypto crypto, int pool)
      throws Exception {
    String workload = required(options, "--workload");
    int concurrency = Integer.parseInt(options.getOrDefault("--concurrency", "64"));
    int warmupSeconds = Integer.parseInt(options.getOrDefault("--warmup-seconds", "10"));
    int seconds = Integer.parseInt(options.getOrDefault("--seconds", "30"));
    boolean probe = options.containsKey("--probe");
    Workloads.Request request = Workloads.request(workload, database, crypto);
    Histogram latencies = new Histogram();
    LongAdder errors = new LongAdder();
    AtomicReference<String> firstError = new AtomicReference<>();
    Recording recording = probe ? startPinRecording() : null;
    long measureFrom = System.nanoTime() + warmupSeconds * 1_000_000_000L;
    long end = measureFrom + seconds * 1_000_000_000L;
    List<Thread> tasks = new ArrayList<>(concurrency);
    for (int task = 0; task < concurrency; task++) {
      SplittableRandom random = new SplittableRandom(SEED + task);
      tasks.add(
          Thread.startVirtualThread(
              () -> {
                while (true) {
                  long started = System.nanoTime();
                  if (started >= end) {
                    return;
                  }
                  Result<?> result = request.issue(random);
                  long finished = System.nanoTime();
                  if (started >= measureFrom && finished <= end) {
                    latencies.record(finished - started);
                    if (!result.isOk()) {
                      errors.increment();
                      firstError.compareAndSet(null, result.toString());
                    }
                  }
                }
              }));
    }
    ConcurrentLinkedQueue<Long> probeDelays = new ConcurrentLinkedQueue<>();
    if (probe) {
      runProbe(measureFrom, end, probeDelays);
    }
    for (Thread task : tasks) {
      task.join();
    }
    if (firstError.get() != null) {
      System.err.println("first error: " + firstError.get());
    }
    long requests = latencies.count();
    StringBuilder json = new StringBuilder(256);
    json.append(
        String.format(
            Locale.ROOT,
            "{\"arm\":\"%s\",\"workload\":\"%s\",\"concurrency\":%d,\"pool\":%d,\"seconds\":%d,"
                + "\"requests\":%d,\"errors\":%d,\"rps\":%.1f,\"p50_us\":%.1f,\"p90_us\":%.1f,"
                + "\"p99_us\":%.1f,\"p999_us\":%.1f,\"max_us\":%.1f,\"rss_mb\":%.1f,"
                + "\"cpu_seconds\":%.2f",
            database.arm(),
            workload,
            concurrency,
            pool,
            seconds,
            requests,
            errors.sum(),
            requests / (double) Math.max(seconds, 1),
            latencies.percentileNanos(50) / 1e3,
            latencies.percentileNanos(90) / 1e3,
            latencies.percentileNanos(99) / 1e3,
            latencies.percentileNanos(99.9) / 1e3,
            latencies.maxNanos() / 1e3,
            peakRssMb(),
            cpuSeconds()));
    if (probe) {
      List<Long> delays = probeDelays.stream().sorted().toList();
      long p99 = delays.isEmpty() ? 0 : delays.get((int) Math.ceil(delays.size() * 0.99) - 1);
      long max = delays.isEmpty() ? 0 : delays.getLast();
      json.append(
          String.format(
              Locale.ROOT,
              ",\"probes\":%d,\"probe_p99_us\":%.1f,\"probe_max_us\":%.1f,\"pinned_events\":%d",
              delays.size(),
              p99 / 1e3,
              max / 1e3,
              pinnedEvents(recording)));
    }
    System.out.println(json.append('}'));
  }

  private static void runProbe(long measureFrom, long end, ConcurrentLinkedQueue<Long> delays)
      throws InterruptedException {
    Thread launcher =
        Thread.ofPlatform()
            .daemon()
            .start(
                () -> {
                  long next = measureFrom;
                  while (next < end) {
                    long wait = next - System.nanoTime();
                    if (wait > 0) {
                      try {
                        Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                      }
                    }
                    long launched = System.nanoTime();
                    Thread.startVirtualThread(() -> delays.add(System.nanoTime() - launched));
                    next += PROBE_INTERVAL_NANOS;
                  }
                });
    launcher.join();
  }

  private static Recording startPinRecording() {
    try {
      Recording recording = new Recording();
      recording.enable(PINNED_EVENT).withoutThreshold();
      recording.start();
      return recording;
    } catch (RuntimeException | LinkageError e) {
      System.err.println("JFR is unavailable, pinned events are not counted: " + e);
      return null;
    }
  }

  private static long pinnedEvents(Recording recording) throws IOException {
    if (recording == null) {
      return -1;
    }
    Path file = Files.createTempFile("spike-pinned", ".jfr");
    try (recording) {
      recording.stop();
      recording.dump(file);
      List<RecordedEvent> pinned =
          RecordingFile.readAllEvents(file).stream()
              .filter(event -> event.getEventType().getName().equals(PINNED_EVENT))
              .toList();
      pinned.stream()
          .map(event -> event.getString("pinnedReason") + " at " + topFrames(event))
          .distinct()
          .forEach(where -> System.err.println("pinned: " + where));
      return pinned.size();
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static String topFrames(RecordedEvent event) {
    if (event.getStackTrace() == null) {
      return "unknown";
    }
    return event.getStackTrace().getFrames().stream()
        .limit(12)
        .map(frame -> frame.getMethod().getType().getName() + "." + frame.getMethod().getName())
        .toList()
        .toString();
  }

  private static Result<Database> open(String arm, ConnInfo info, int pool) throws Exception {
    return switch (arm) {
      case "java-wire" -> WireDatabase.open(info, pool);
      case "jdbc" -> openBaseline(info, pool);
      default -> throw new IllegalArgumentException("--arm must be java-wire or jdbc: " + arm);
    };
  }

  @SuppressWarnings("unchecked")
  private static Result<Database> openBaseline(ConnInfo info, int pool) throws Exception {
    return (Result<Database>)
        Class.forName("spike.jdbc.JdbcDatabase")
            .getMethod("open", ConnInfo.class, int.class)
            .invoke(null, info, pool);
  }

  private static double peakRssMb() throws IOException {
    for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
      if (line.startsWith("VmHWM:")) {
        return Long.parseLong(line.replaceAll("\\D", "")) / 1024.0;
      }
    }
    return -1;
  }

  /** utime + stime from /proc/self/stat, in clock ticks of 1/100 s (USER_HZ on Linux). */
  private static double cpuSeconds() throws IOException {
    String stat = Files.readString(Path.of("/proc/self/stat"));
    String[] fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
    return (Long.parseLong(fields[11]) + Long.parseLong(fields[12])) / 100.0;
  }

  private static Map<String, String> parse(String[] args) {
    Map<String, String> options = new HashMap<>();
    for (int i = 0; i < args.length; i++) {
      if (SWITCHES.contains(args[i])) {
        options.put(args[i], "true");
      } else if (args[i].startsWith("--") && i + 1 < args.length) {
        options.put(args[i], args[++i]);
      } else {
        throw new IllegalArgumentException("unexpected argument: " + args[i]);
      }
    }
    return options;
  }

  private static String required(Map<String, String> options, String name) {
    String value = options.get(name);
    if (value == null) {
      throw new IllegalArgumentException(name + " is required");
    }
    return value;
  }
}
