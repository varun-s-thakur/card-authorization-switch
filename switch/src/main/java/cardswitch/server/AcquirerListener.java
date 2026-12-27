package cardswitch.server;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.INFO;
import static java.lang.System.Logger.Level.WARNING;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * The acquirer port: the accept loop, the cap on connections, the registry of open ones and
 * shutdown. Open until {@link #close()}.
 */
public final class AcquirerListener implements AutoCloseable {

  /** Options set on each accepted socket, for tests that need small buffers. */
  @FunctionalInterface
  interface SocketSetup {
    void apply(Socket socket) throws IOException;
  }

  private static final System.Logger LOG = System.getLogger(AcquirerListener.class.getName());

  /**
   * How much longer than the drain deadline shutdown waits for the threads to end, those that work
   * on a message and are interrupted at the deadline included.
   */
  private static final Duration SHUTDOWN_MARGIN = Duration.ofSeconds(1);

  private final SwitchConfig config;
  private final MessageHandler handler;
  private final LongSupplier connectionIds;
  private final SocketSetup socketSetup;
  private final ServerSocket server;
  private final Semaphore permits;
  // Since the start. For the metrics.
  private final LongAdder refusedAtCap = new LongAdder();
  // Capped by the permits: a connection takes one before it is added and gives it back after it
  // was removed.
  private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
  private final ConnectionThreads threads = new ConnectionThreads();
  private final WriteWatchdog watchdog;
  private final AtomicBoolean closing = new AtomicBoolean();
  private final CountDownLatch stopping = new CountDownLatch(1);
  private final CountDownLatch acceptEnded = new CountDownLatch(1);
  private final CountDownLatch closed = new CountDownLatch(1);

  private AcquirerListener(
      SwitchConfig config,
      MessageHandler handler,
      LongSupplier connectionIds,
      SocketSetup socketSetup,
      ServerSocket server) {
    this.config = config;
    this.handler = handler;
    this.connectionIds = connectionIds;
    this.socketSetup = socketSetup;
    this.server = server;
    this.permits = new Semaphore(config.maxConnections());
    this.watchdog = new WriteWatchdog(config.connectionLimits().writeTimeout());
  }

  /**
   * Listens on the configured address and port and starts to accept.
   *
   * @throws IOException if the address can't be bound
   */
  public static AcquirerListener open(SwitchConfig config, MessageHandler handler)
      throws IOException {
    return open(config, handler, socket -> {});
  }

  static AcquirerListener open(SwitchConfig config, MessageHandler handler, SocketSetup setup)
      throws IOException {
    return open(config, handler, new AtomicLong()::incrementAndGet, setup);
  }

  /**
   * @param connectionIds gives each connection its number in the log. Share it with the issuer
   *     links, so that a {@code conn} names one connection only
   */
  static AcquirerListener open(
      SwitchConfig config, MessageHandler handler, LongSupplier connectionIds, SocketSetup setup)
      throws IOException {
    ServerSocket server = new ServerSocket();
    try {
      server.bind(new InetSocketAddress(config.address(), config.port()));
    } catch (IOException e) {
      server.close();
      throw e;
    }
    AcquirerListener listener = new AcquirerListener(config, handler, connectionIds, setup, server);
    listener.threads.start(listener::accept);
    LOG.log(
        INFO,
        "event=start address=" + config.address().getHostAddress() + " port=" + listener.port());
    return listener;
  }

  /** The port listened on, which the system chose if the configured one was 0. */
  public int port() {
    return server.getLocalPort();
  }

  /** Connections that were closed at once because the port was full, since it was opened. */
  public long refusedConnections() {
    return refusedAtCap.sum();
  }

  /**
   * Shutdown: stops accepting, closes every connection in order, all at the same time, interrupts
   * the work that is still going on at the drain deadline, then stops the watchdog. Blocks for the
   * drain timeout and about two seconds more at most. A second caller waits for the first.
   */
  @Override
  public void close() {
    Duration wait = config.connectionLimits().drainTimeout().plus(SHUTDOWN_MARGIN);
    boolean first = closing.compareAndSet(false, true);
    try {
      if (!first) {
        // Longer than the first caller can take, which also has the watchdog to stop.
        if (!closed.await(wait.plus(SHUTDOWN_MARGIN.multipliedBy(2)).toNanos(), NANOSECONDS)) {
          LOG.log(ERROR, "event=bug error=shutdown_did_not_end");
        }
        return;
      }
      shutDown(wait);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      if (first) {
        // Also the way out if the wait above was cut short.
        threads.shutdown();
        threads.interruptWork();
        connections.forEach(c -> c.closeNow(Connection.CloseReason.SHUTDOWN));
        watchdog.close();
        // Before the latch: a second caller may end the program as soon as it returns.
        LOG.log(INFO, "event=stop");
        closed.countDown();
      }
    }
  }

  List<Connection> connections() {
    return List.copyOf(connections);
  }

  /** True once no thread of this listener is left. */
  boolean isTerminated() {
    return threads.isTerminated() && watchdog.isTerminated();
  }

  ConnectionThreads threads() {
    return threads;
  }

  ServerSocket serverSocket() {
    return server;
  }

  /** One deadline for all waits, so that together they take no longer than {@code wait}. */
  private void shutDown(Duration wait) throws InterruptedException {
    long start = System.nanoTime();
    long deadline = start + wait.toNanos();
    long drained = start + config.connectionLimits().drainTimeout().toNanos();
    stopping.countDown();
    try {
      server.close();
    } catch (IOException e) {
      LOG.log(WARNING, "event=close_failed error=" + e.getClass().getSimpleName());
    }
    // Once the accept loop has ended, no connection is added behind our back.
    if (!acceptEnded.await(deadline - System.nanoTime(), NANOSECONDS)) {
      LOG.log(ERROR, "event=bug error=accept_did_not_end");
    }
    connections.forEach(c -> c.closeOrderly(Connection.CloseReason.SHUTDOWN));
    // A reader may still start the work on the message it has in hand, so work ends second.
    threads.shutdownConnections();
    boolean ended = threads.awaitConnections(deadline - System.nanoTime());
    // What still runs belongs to connections that have closed. Its result can only be stored.
    threads.shutdown();
    if (!threads.awaitWork(drained - System.nanoTime())) {
      threads.interruptWork();
      ended &= threads.awaitWork(deadline - System.nanoTime());
    }
    if (!ended) {
      LOG.log(ERROR, "event=bug error=threads_left_at_shutdown");
    }
  }

  /** {@code accept} is the one call without a timeout: closing the server socket ends it. */
  private void accept() {
    Thread.currentThread().setName("acquirer-accept");
    try {
      while (stopping.getCount() > 0) {
        try {
          admit(server.accept());
        } catch (IOException e) {
          if (stopping.getCount() == 0) {
            return;
          }
          LOG.log(ERROR, "event=accept_failed error=" + e.getClass().getSimpleName());
          if (stopping.await(config.acceptRetryPause().toNanos(), NANOSECONDS)) {
            return;
          }
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      acceptEnded.countDown();
    }
  }

  private void admit(Socket socket) {
    if (!permits.tryAcquire()) {
      refusedAtCap.increment();
      LOG.log(WARNING, "event=connection_refused reason=cap");
      discard(socket);
      return;
    }
    long id = connectionIds.getAsLong();
    Connection connection = null;
    boolean started = false;
    try {
      // Frames are small and must not wait for each other.
      socket.setTcpNoDelay(true);
      socketSetup.apply(socket);
      connection =
          new Connection(
              id, socket, config.connectionLimits(), handler, watchdog, new Registered());
      connections.add(connection);
      // Checked after the add: shutdown either finds the connection or is seen here.
      if (stopping.getCount() > 0) {
        LOG.log(INFO, "event=connect conn=" + id);
        connection.start(threads);
        started = true;
      }
    } catch (IOException e) {
      LOG.log(WARNING, "event=connect_failed conn=" + id + " error=" + e.getClass().getName());
    } catch (RuntimeException | OutOfMemoryError e) {
      // The accept loop goes on: one socket must not end the port. An OutOfMemoryError is what a
      // thread that can't be started looks like.
      LOG.log(ERROR, "event=bug conn=" + id + " error=" + e.getClass().getName());
    } finally {
      if (!started) {
        if (connection == null) {
          permits.release();
          discard(socket);
        } else {
          // It gives its own permit back.
          connection.closeNow(
              stopping.getCount() > 0
                  ? Connection.CloseReason.BUG
                  : Connection.CloseReason.SHUTDOWN);
        }
      }
    }
  }

  /**
   * A connection keeps its place until its last work has ended. Otherwise a peer that sends and
   * hangs up again and again could have any number of messages worked on at the same time.
   */
  private final class Registered implements Connection.CloseListener {

    @Override
    public void closed(Connection connection) {
      connections.remove(connection);
    }

    @Override
    public void workEnded(Connection connection) {
      permits.release();
    }
  }

  private static void discard(Socket socket) {
    try {
      socket.close();
    } catch (IOException e) {
      LOG.log(WARNING, "event=close_failed error=" + e.getClass().getSimpleName());
    }
  }
}
