package monolith.pg.queue;

import java.time.Duration;
import monolith.pg.runtime.PgPool;
import monolith.pg.runtime.Result;
import org.junit.jupiter.api.Test;

/** Review repro: closing a worker twice. Kept apart because it can take the JVM down. */
class ReviewCrashIT {

  @Test
  void closingTwice() {
    try (PgPool pool = new PgPool(System.getenv("MONOLITH_TEST_CONNINFO"), 2)) {
      var c = pool.lease().getOrThrow();
      Queue.install(c).getOrThrow();
      pool.release(c);
      Worker worker = Queue.worker(pool, "t").withPollInterval(Duration.ofMillis(50))
          .onMessage((conn, m) -> Result.success(null)).start();
      worker.close();
      System.out.println("EVIDENCE first close returned");
      worker.close();
      System.out.println("EVIDENCE second close returned");
    }
  }
}
