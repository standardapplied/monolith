package spike;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import spike.Result.Err;
import spike.Result.Ok;

final class Bench {

  private static final Set<String> SWITCHES = Set.of("setup", "check", "ping", "probe", "sequential-tx");
  private static final List<String> SCHEMA =
      List.of(
          "DROP TABLE IF EXISTS world, patient, ledger_head, ledger",
          "CREATE TABLE world (id int PRIMARY KEY, randomnumber int NOT NULL)",
          "CREATE TABLE patient (id uuid PRIMARY KEY, tenant text NOT NULL, name text NOT NULL, ssn bytea NOT NULL)",
          "CREATE TABLE ledger_head (tenant text PRIMARY KEY, seq bigint NOT NULL, hash bytea NOT NULL)",
          "CREATE TABLE ledger (tenant text NOT NULL, seq bigint NOT NULL, prev_hash bytea NOT NULL,"
              + " entry_hash bytea NOT NULL, payload bytea NOT NULL, PRIMARY KEY (tenant, seq))",
          "INSERT INTO world SELECT g, 1 + floor(random() * 10000)::int FROM generate_series(1, 10000) g",
          "INSERT INTO ledger_head SELECT 't' || lpad(g::text, 2, '0'), 0, decode(repeat('00', 32), 'hex')"
              + " FROM generate_series(0, 63) g");

  private static final class Samples {
    private long[] nanos = new long[1 << 14];
    private int count;
    private long errors;

    void add(long value) {
      if (count == nanos.length) {
        nanos = Arrays.copyOf(nanos, count * 2);
      }
      nanos[count++] = value;
    }
  }

  private Bench() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> options = parse(args);
    String conninfo = options.getOrDefault("conninfo", "host=localhost port=5432 dbname=spike user=postgres");
    int poolSize = options.containsKey("ping") ? 1 : integer(options, "pool", 16);
    Pool pool =
        switch (Pool.open(conninfo, poolSize, integer(options, "pollers", 1))) {
          case Ok<Pool> ok -> ok.value();
          case Err<Pool> err -> throw new IllegalStateException("cannot open the pool: " + err.error());
        };
    boolean batched = !options.containsKey("sequential-tx");
    int status;
    if (options.containsKey("ping")) {
      status = ping(pool);
    } else if (options.containsKey("setup")) {
      status = setup(pool);
    } else if (options.containsKey("check")) {
      status = check(pool, batched);
    } else {
      status = load(pool, options, poolSize, batched);
    }
    pool.close();
    System.exit(status);
  }

  private static int ping(Pool pool) {
    Result<Integer> one = pool.query(Statement.of("SELECT 1"), rows -> rows.int4(0, 0));
    System.out.println("{\"arm\":\"ffm-async\",\"ping\":\"" + one + "\"}");
    return one.equals(Result.ok(1)) ? 0 : 1;
  }

  private static int setup(Pool pool) {
    for (String sql : SCHEMA) {
      if (pool.run(Query.exec(Statement.of(sql))) instanceof Err<Void> err) {
        System.err.println("setup failed: " + err.error() + " in: " + sql);
        return 1;
      }
    }
    System.err.println("setup complete");
    return 0;
  }

  private static int check(Pool pool, boolean batched) throws InterruptedException {
    List<String> failures = Check.run(pool, batched);
    failures.forEach(failure -> System.err.println("CHECK FAILED: " + failure));
    System.err.println(failures.isEmpty() ? "all checks passed" : failures.size() + " checks failed");
    return failures.isEmpty() ? 0 : 1;
  }

  private static int load(Pool pool, Map<String, String> options, int poolSize, boolean batched)
      throws InterruptedException {
    String workload = options.getOrDefault("workload", "point");
    int concurrency = integer(options, "concurrency", 64);
    int seconds = integer(options, "seconds", 30);
    if (request(workload, 0, batched).apply(pool) instanceof Err<?> err) {
      System.err.println("first request failed: " + err.error());
      return 1;
    }
    long start = System.nanoTime();
    long measureFrom = start + integer(options, "warmup-seconds", 10) * 1_000_000_000L;
    long end = measureFrom + seconds * 1_000_000_000L;
    AtomicReference<String> firstError = new AtomicReference<>();

    Probe probe = options.containsKey("probe") ? Probe.start() : null;
    Samples[] samples = new Samples[concurrency];
    Thread[] tasks = new Thread[concurrency];
    for (int task = 0; task < concurrency; task++) {
      Samples mine = samples[task] = new Samples();
      Function<Pool, Result<?>> request = request(workload, task, batched);
      tasks[task] =
          Thread.startVirtualThread(
              () -> {
                long begin;
                while ((begin = System.nanoTime()) < end) {
                  Result<?> result = request.apply(pool);
                  long finish = System.nanoTime();
                  if (begin >= measureFrom && finish <= end) {
                    mine.add(finish - begin);
                    if (result instanceof Err<?> err) {
                      mine.errors++;
                      firstError.compareAndSet(null, err.error().toString());
                    }
                  }
                }
              });
    }
    for (Thread task : tasks) {
      task.join();
    }
    String probeJson = probe == null ? "" : probe.stop();

    long requests = 0;
    long errors = 0;
    for (Samples each : samples) {
      requests += each.count;
      errors += each.errors;
    }
    long[] all = new long[Math.toIntExact(requests)];
    int offset = 0;
    for (Samples each : samples) {
      System.arraycopy(each.nanos, 0, all, offset, each.count);
      offset += each.count;
    }
    Arrays.sort(all);
    if (firstError.get() != null) {
      System.err.println("first error: " + firstError.get());
    }
    System.out.println(
        String.format(
            Locale.ROOT,
            "{\"arm\":\"ffm-async\",\"workload\":\"%s\",\"concurrency\":%d,\"pool\":%d,\"seconds\":%d,\"requests\":%d,"
                + "\"errors\":%d,\"rps\":%.1f,\"p50_us\":%d,\"p90_us\":%d,\"p99_us\":%d,\"p999_us\":%d,\"max_us\":%d,"
                + "\"rss_mb\":%d,\"cpu_seconds\":%.2f%s}",
            workload, concurrency, poolSize, seconds, requests, errors, (double) requests / seconds,
            percentile(all, 0.50), percentile(all, 0.90), percentile(all, 0.99), percentile(all, 0.999),
            percentile(all, 1.0), peakRssMb(), cpuSeconds(), probeJson));
    return 0;
  }

  private static Function<Pool, Result<?>> request(String workload, int task, boolean batched) {
    SplittableRandom random = new SplittableRandom(1_000_003L * (task + 1));
    SplittableRandom unique = new SplittableRandom(System.nanoTime() ^ task);
    return switch (workload) {
      case "point" -> pool -> Workloads.point(pool, randomId(random));
      case "multi20" -> pool -> Workloads.multi(pool, random.ints(20, 1, Workloads.WORLD_ROWS + 1).toArray());
      case "update" -> pool -> Workloads.update(pool, randomId(random), randomId(random));
      case "regulated" ->
          pool -> {
            byte[] payload = new byte[32];
            random.nextBytes(payload);
            String tenant = Workloads.tenant(random.nextInt(Workloads.TENANTS));
            return Workloads.regulated(pool, tenant, new UUID(unique.nextLong(), unique.nextLong()), payload, batched);
          };
      default -> throw new IllegalArgumentException("unknown workload: " + workload);
    };
  }

  private static int randomId(SplittableRandom random) {
    return 1 + random.nextInt(Workloads.WORLD_ROWS);
  }

  static long percentile(long[] sortedNanos, double fraction) {
    if (sortedNanos.length == 0) {
      return 0;
    }
    int index = Math.max(0, (int) Math.ceil(fraction * sortedNanos.length) - 1);
    return sortedNanos[index] / 1000;
  }

  private static long peakRssMb() {
    try {
      for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
        if (line.startsWith("VmHWM:")) {
          return Long.parseLong(line.replaceAll("\\D", "")) / 1024;
        }
      }
    } catch (Exception e) {
      System.err.println("cannot read peak RSS: " + e);
    }
    return -1;
  }

  private static double cpuSeconds() {
    return ProcessHandle.current().info().totalCpuDuration().map(d -> d.toNanos() / 1e9).orElse(-1.0);
  }

  private static int integer(Map<String, String> options, String name, int fallback) {
    return options.containsKey(name) ? Integer.parseInt(options.get(name)) : fallback;
  }

  private static Map<String, String> parse(String[] args) {
    Map<String, String> options = new HashMap<>();
    for (int i = 0; i < args.length; i++) {
      if (!args[i].startsWith("--")) {
        throw new IllegalArgumentException("unexpected argument: " + args[i]);
      }
      String name = args[i].substring(2);
      if (SWITCHES.contains(name)) {
        options.put(name, "true");
      } else if (i + 1 < args.length) {
        options.put(name, args[++i]);
      } else {
        throw new IllegalArgumentException("missing value for --" + name);
      }
    }
    return options;
  }
}
