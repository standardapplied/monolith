package spike;

import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_INT_UNALIGNED;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static spike.Libpq.MEM;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;

final class Poller {

  static final int READABLE = 0x1;
  static final int WRITABLE = 0x4;
  static final int EVENT_SIZE = packedEvents() ? 12 : 16;

  private static final int EVENT_DATA_OFFSET = packedEvents() ? 4 : 8;
  private static final int EPOLLONESHOT = 1 << 30;
  private static final int EPOLL_CTL_ADD = 1;
  private static final int EPOLL_CTL_MOD = 3;
  private static final int EINTR = 4;
  private static final int BATCH = 256;
  private static final int MAX_FD = 1 << 16;

  private static final Linker LINKER = Linker.nativeLinker();
  private static final StructLayout CAPTURE = Linker.Option.captureStateLayout();
  private static final VarHandle ERRNO = CAPTURE.varHandle(MemoryLayout.PathElement.groupElement("errno"));
  private static final MethodHandle EPOLL_CREATE1 = libc("epoll_create1", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
  private static final MethodHandle EPOLL_CTL =
      libc("epoll_ctl", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG));
  private static final MethodHandle EPOLL_WAIT =
      libc(
          "epoll_wait",
          FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT),
          Linker.Option.captureCallState("errno"));

  private final int epoll;
  private final AtomicReferenceArray<Conn> connections = new AtomicReferenceArray<>(MAX_FD);

  Poller(String name) {
    try {
      epoll = (int) EPOLL_CREATE1.invokeExact(0);
    } catch (Throwable t) {
      throw Libpq.unexpected(t);
    }
    if (epoll < 0) {
      throw new IllegalStateException("epoll_create1 failed");
    }
    Thread.ofPlatform().daemon().name(name).start(this::loop);
  }

  void register(Conn conn) {
    if (conn.socket < 0 || conn.socket >= MAX_FD) {
      throw new IllegalStateException("socket descriptor out of range: " + conn.socket);
    }
    connections.set(conn.socket, conn);
    control(EPOLL_CTL_ADD, conn, 0);
  }

  void unregister(Conn conn) {
    connections.compareAndSet(conn.socket, conn, null);
  }

  int await(Conn conn, int interest) {
    conn.readiness = 0;
    conn.waiter = Thread.currentThread();
    control(EPOLL_CTL_MOD, conn, interest);
    int readiness;
    while ((readiness = conn.readiness) == 0) {
      if (Thread.currentThread().isInterrupted()) {
        return 0;
      }
      LockSupport.park(this);
    }
    return readiness;
  }

  private void control(int operation, Conn conn, int interest) {
    MEM.set(JAVA_INT_UNALIGNED, conn.event, interest | EPOLLONESHOT);
    MEM.set(JAVA_INT_UNALIGNED, conn.event + EVENT_DATA_OFFSET, conn.socket);
    int status;
    try {
      status = (int) EPOLL_CTL.invokeExact(epoll, operation, conn.socket, conn.event);
    } catch (Throwable t) {
      throw Libpq.unexpected(t);
    }
    if (status != 0) {
      throw new IllegalStateException("epoll_ctl failed for socket " + conn.socket);
    }
  }

  private void loop() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment events = arena.allocate((long) EVENT_SIZE * BATCH);
      MemorySegment state = arena.allocate(CAPTURE);
      while (true) {
        int ready = (int) EPOLL_WAIT.invokeExact(state, epoll, events.address(), BATCH, -1);
        if (ready < 0) {
          int errno = (int) ERRNO.get(state, 0L);
          if (errno == EINTR) {
            continue;
          }
          throw new IllegalStateException("epoll_wait failed, errno " + errno);
        }
        for (int i = 0; i < ready; i++) {
          long offset = (long) i * EVENT_SIZE;
          int readiness = events.get(JAVA_INT_UNALIGNED, offset);
          Conn conn = connections.get(events.get(JAVA_INT_UNALIGNED, offset + EVENT_DATA_OFFSET));
          if (conn != null) {
            conn.readiness = readiness;
            LockSupport.unpark(conn.waiter);
          }
        }
      }
    } catch (Throwable t) {
      t.printStackTrace();
      Runtime.getRuntime().halt(70);
    }
  }

  private static boolean packedEvents() {
    String arch = System.getProperty("os.arch");
    return arch.equals("amd64") || arch.equals("x86_64");
  }

  private static MethodHandle libc(String name, FunctionDescriptor descriptor, Linker.Option... options) {
    MemorySegment symbol = LINKER.defaultLookup().find(name).orElseThrow(() -> new UnsatisfiedLinkError(name));
    return LINKER.downcallHandle(symbol, descriptor, options);
  }
}
