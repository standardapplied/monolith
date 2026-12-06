package monolith.pg.helidon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.socket.SocketContext;
import io.helidon.websocket.WsSession;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import monolith.pg.reactive.ReactiveHub;
import monolith.pg.runtime.PgInvalidationRule;
import monolith.pg.runtime.PgPool;
import monolith.pg.runtime.WalChange;
import org.junit.jupiter.api.Test;

/** Review repros for the WebSocket adapter. */
class WsStaleReproTest {

  private static final class Session implements WsSession {
    int sends;
    Integer closeCode;
    @Override public WsSession send(String text, boolean last) { sends++; return this; }
    @Override public WsSession send(BufferData data, boolean last) { sends++; return this; }
    @Override public WsSession ping(BufferData d) { return this; }
    @Override public WsSession pong(BufferData d) { return this; }
    @Override public WsSession close(int code, String reason) { closeCode = code; return this; }
    @Override public WsSession terminate() { return this; }
    @Override public SocketContext socketContext() { return null; }
  }

  private static PgInvalidationRule rule() {
    return new PgInvalidationRule() {
      @Override public String query() { return "Q"; }
      @Override public String[] tables() { return new String[] {"t"}; }
      @Override public Set<String> affectedParams(String t, Function<String, Set<String>> v, PgPool p) {
        return v.apply("k");
      }
    };
  }

  @Test
  void aFailedRequeryAfterAnInvalidationIsRetriedOrTheClientIsTold() {
    var hub = new ReactiveHub(null, List.of(rule()));
    var runs = new AtomicInteger();
    var listener = LiveQueryWsListener.builder(hub).allowAllForDevelopment()
        .query("Q", p -> {
          if (runs.incrementAndGet() == 2) throw new IllegalStateException("pool exhausted");
          return new byte[0];
        }).build();
    var s = new Session();
    listener.onMessage(s, "Q:p1", true);
    hub.apply(new WalChange("t", Map.of("k", Set.of("p1"))));
    assertTrue(s.sends == 2 || s.closeCode != null || runs.get() > 2,
        "the re-query for a change failed: sends=" + s.sends + ", closed=" + s.closeCode + ", runner calls="
            + runs.get() + " -> the client keeps the pre-change result with no signal");
  }

  @Test
  void aSubscriptionWhoseFirstQueryFailsIsRejected() {
    var hub = new ReactiveHub(null, List.of(rule()));
    var listener = LiveQueryWsListener.builder(hub).allowAllForDevelopment()
        .query("Q", boardId -> UUID.fromString(boardId).toString().getBytes()).build();
    var s = new Session();
    listener.onMessage(s, "Q:not-a-uuid", true);
    assertTrue(s.sends == 1 || s.closeCode != null,
        "malformed param (collab example's runner shape): sends=" + s.sends + ", closed=" + s.closeCode
            + " -> socket left open, subscribed, silent");
  }

  @Test
  void aFragmentedTextFrameSubscribesToTheWholeParam() {
    var hub = new ReactiveHub(null, List.of(rule()));
    var seen = new CopyOnWriteArrayList<String>();
    var listener = LiveQueryWsListener.builder(hub).allowAllForDevelopment()
        .query("Q", p -> { seen.add(p); return new byte[0]; }).build();
    var s = new Session();
    listener.onMessage(s, "Q:tenant-1", false);
    listener.onMessage(s, "23", true);
    assertEquals(List.of("tenant-123"), seen, "subscribed on a partial frame");
  }

  @Test
  void theExampleWiringBuilds() {
    var hub = new ReactiveHub(null, List.of());
    LiveQueryWsListener.builder(hub).query("BoardTasks", p -> new byte[0]).build();
  }
}
