package cardswitch.issuer;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.INFO;
import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.TestCards;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One simulated issuer on one port. Open until {@link #close()}. It can be taken down and brought
 * back in between with {@link #outage}; balances and remembered requests survive that.
 */
public final class IssuerSim implements AutoCloseable {

  /** The decision about one {@code 0100}. */
  public record Answered(String rrn, ResponseCode code) {}

  /** The open port and the thread that accepts on it. They start and end together. */
  private record Listener(ServerSocket server, Thread acceptor) {}

  private static final System.Logger LOG = System.getLogger(IssuerSim.class.getName());

  private static final int BACKLOG = 16;
  private static final Duration ACCEPT_RETRY_PAUSE = Duration.ofMillis(100);
  private static final Duration CLOSE_WAIT = Duration.ofSeconds(2);
  private static final Duration REOPEN_PAUSE = Duration.ofMillis(100);

  /** For the change before this one. That takes the reopen wait and the close wait at most. */
  private static final Duration CHANGE_MARGIN = Duration.ofSeconds(10);

  private final IssuerSimConfig config;
  private final int port;
  private final IssuerRules rules;
  private final Responder responder;
  private final Semaphore permits;
  // Capped by the permits: a connection is added with one and removed as it gives it back.
  private final Set<IssuerConnection> connections = ConcurrentHashMap.newKeySet();
  private final Silence silence = new Silence();
  // Ends the wait for a port that is taken.
  private final CountDownLatch stopping = new CountDownLatch(1);

  // Lock order: changes, then state. Changes makes one outage follow the other. It is held while
  // the port and connections close and open (docs/design.md section 29); no connection takes it.
  private final ReentrantLock changes = new ReentrantLock();

  // Guards the fields below, and the step from looking at them to adding a connection: whoever
  // changes them under it and then closes all connections has missed none. Held for a moment only.
  private final Object state = new Object();
  private boolean closing;
  private Outage outage = Outage.NONE;
  // Empty during REFUSE.
  private Optional<Listener> listener = Optional.empty();
  private long lastId;

  private IssuerSim(IssuerSimConfig config, int port) {
    this.config = config;
    this.port = port;
    this.rules =
        new IssuerRules(
            TestCards.deck(config.bin(), config.cards(), config.seed()),
            config.balance(),
            config.limit(),
            config.declinePercent(),
            config.seed(),
            config.keptRequests());
    this.responder = new Responder(config, rules);
    this.permits = new Semaphore(config.maxConnections());
  }

  /**
   * Makes the cards, listens and starts to accept.
   *
   * @throws IOException if the address can't be listened on
   */
  public static IssuerSim open(IssuerSimConfig config) throws IOException {
    ServerSocket server = listen(config, config.port());
    boolean opened = false;
    try {
      IssuerSim sim = new IssuerSim(config, server.getLocalPort());
      opened = sim.accepting(server, Outage.NONE);
      LOG.log(
          INFO,
          "event=start address="
              + config.address().getHostAddress()
              + " port="
              + sim.port()
              + " bin="
              + config.bin()
              + " cards="
              + config.cards());
      return sim;
    } finally {
      if (!opened) {
        server.close();
      }
    }
  }

  /**
   * The port listened on, which the system chose if the configured one was 0. It stays the same,
   * also while it is closed.
   */
  public int port() {
    return port;
  }

  /** How the issuer is down at the moment. */
  public Outage outage() {
    synchronized (state) {
      return outage;
    }
  }

  /**
   * Takes the issuer down in this way, or brings it back with {@link Outage#NONE}. When it returns,
   * the new kind holds. Does nothing if it held before, or after {@link #close()}.
   *
   * <p>Only the way back from {@link Outage#REFUSE} can fail: if the port is still taken after
   * {@link IssuerSimConfig#reopenWait}, it stays closed and {@link #outage()} stays as it is.
   *
   * <p>Blocks for the time of a change that another thread is making, for up to 2 s until threads
   * have ended, and for the reopen wait. An interrupt that comes before the change begins, or while
   * the port is still taken, leaves the kind as it is. Later it ends only the waiting for threads.
   *
   * @throws IllegalStateException if the change of another thread does not end
   */
  public void outage(Outage kind) throws InterruptedException {
    Objects.requireNonNull(kind, "kind");
    if (!awaitChange()) {
      throw new IllegalStateException("another change of the outage did not end");
    }
    try {
      Outage before;
      synchronized (state) {
        if (closing || outage == kind) {
          return;
        }
        before = outage;
      }
      if (before == Outage.REFUSE) {
        reopen(kind);
      } else {
        change(kind);
      }
    } finally {
      changes.unlock();
    }
  }

  /** What a card has left; empty for a card this issuer does not have. */
  public OptionalLong balance(Pan card) {
    return rules.balance(card);
  }

  /** How many authorizations came that had come before. A correct switch causes none. */
  public long requestsSeenBefore() {
    return rules.requestsSeenBefore();
  }

  /** How many advices came for a request that had been reversed before. */
  public long advicesSeenBefore() {
    return rules.advicesSeenBefore();
  }

  /** How many answers {@link IssuerSimConfig#dropPercent} has lost. */
  public long answersDropped() {
    return responder.answersDropped();
  }

  /** The last decisions, the oldest first. A request is here before its answer is sent. */
  public List<Answered> decisions() {
    return responder.decisions();
  }

  /**
   * Stops accepting and closes every connection; answers still waiting are dropped. Blocks for a
   * few seconds at most.
   */
  @Override
  public void close() {
    Optional<Listener> open;
    synchronized (state) {
      if (closing) {
        return;
      }
      // From here on no connection is added and no port opened.
      closing = true;
      open = listener;
      listener = Optional.empty();
    }
    stopping.countDown();
    boolean interrupted = false;
    boolean alone = false;
    try {
      // A change that is running may have the port and connections in hand, still open. It ends
      // soon: it no longer waits for a port that is taken.
      alone = awaitChange();
      if (!alone) {
        LOG.log(ERROR, "event=bug error=change_did_not_end");
      }
    } catch (InterruptedException e) {
      interrupted = true;
    }
    try {
      shut(open, "shutdown");
    } catch (InterruptedException e) {
      // All is closed: only the waiting for the threads was cut short.
      interrupted = true;
    } finally {
      if (alone) {
        changes.unlock();
      }
    }
    LOG.log(INFO, "event=stop");
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /** Takes the changes lock. False if another thread keeps it for longer than a change can take. */
  private boolean awaitChange() throws InterruptedException {
    Duration wait = config.reopenWait().plus(CLOSE_WAIT).plus(CHANGE_MARGIN);
    return changes.tryLock(wait.toNanos(), TimeUnit.NANOSECONDS);
  }

  /** From any kind but {@link Outage#REFUSE}: the port is open. */
  private void change(Outage kind) throws InterruptedException {
    Optional<Listener> toClose = Optional.empty();
    synchronized (state) {
      if (closing) {
        return;
      }
      become(kind);
      if (kind == Outage.REFUSE) {
        toClose = listener;
        listener = Optional.empty();
      }
    }
    switch (kind) {
      case NONE -> {
        // New connections are taken in and answers go out again.
      }
      case REFUSE, HANG_UP -> shut(toClose, "outage");
      case SILENT -> {
        long deadline = System.nanoTime() + CLOSE_WAIT.toNanos();
        for (IssuerConnection connection : List.copyOf(connections)) {
          if (!connection.awaitSent(until(deadline))) {
            // The peer does not read, so the end of an answer is stuck.
            LOG.log(WARNING, "event=answer_still_sending");
          }
        }
      }
    }
  }

  /** The way back from {@link Outage#REFUSE}, to any other kind. */
  private void reopen(Outage kind) throws InterruptedException {
    long deadline = System.nanoTime() + config.reopenWait().toNanos();
    while (true) {
      try {
        ServerSocket server = listen(config, port);
        if (!accepting(server, kind)) {
          discard(server);
        }
        return;
      } catch (IOException e) {
        if (System.nanoTime() - deadline >= 0) {
          LOG.log(
              ERROR, "event=listen_failed port=" + port + " error=" + e.getClass().getSimpleName());
          return;
        }
      }
      if (stopping.await(REOPEN_PAUSE.toMillis(), TimeUnit.MILLISECONDS)) {
        return;
      }
    }
  }

  private static ServerSocket listen(IssuerSimConfig config, int port) throws IOException {
    ServerSocket server = new ServerSocket();
    boolean bound = false;
    try {
      server.bind(new InetSocketAddress(config.address(), port), BACKLOG);
      bound = true;
      return server;
    } finally {
      if (!bound) {
        server.close();
      }
    }
  }

  /** Accepts on this port from now on, with this kind of outage. False if closed meanwhile. */
  private boolean accepting(ServerSocket server, Outage kind) {
    Thread acceptor = Thread.ofVirtual().name("issuer-accept").unstarted(() -> accept(server));
    synchronized (state) {
      if (closing) {
        return false;
      }
      become(kind);
      listener = Optional.of(new Listener(server, acceptor));
      acceptor.start();
      return true;
    }
  }

  /** The caller holds the state lock. */
  private void become(Outage kind) {
    if (outage != kind) {
      LOG.log(INFO, "event=outage kind=" + kind.name().toLowerCase(Locale.ROOT));
    }
    outage = kind;
    silence.set(kind == Outage.SILENT);
  }

  /**
   * Closes the port, if one is given, and every connection, and then waits for their threads. The
   * caller has made sure that no connection is added any more.
   */
  private void shut(Optional<Listener> port, String reason) throws InterruptedException {
    port.ifPresent(open -> discard(open.server()));
    List<IssuerConnection> open = List.copyOf(connections);
    open.forEach(connection -> connection.close(reason));
    long deadline = System.nanoTime() + CLOSE_WAIT.toNanos();
    if (port.isPresent() && !port.orElseThrow().acceptor().join(until(deadline))) {
      LOG.log(ERROR, "event=bug error=accept_did_not_end");
    }
    for (IssuerConnection connection : open) {
      if (!connection.awaitEnd(until(deadline))) {
        LOG.log(ERROR, "event=bug error=threads_left reason=" + reason);
      }
    }
  }

  private static Duration until(long deadline) {
    return Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
  }

  /** {@code accept} is the one call without a timeout: closing the server socket ends it. */
  private void accept(ServerSocket server) {
    while (!server.isClosed()) {
      try {
        admit(server.accept());
      } catch (IOException e) {
        if (server.isClosed()) {
          return;
        }
        LOG.log(ERROR, "event=accept_failed error=" + e.getClass().getSimpleName());
        try {
          Thread.sleep(ACCEPT_RETRY_PAUSE);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

  /** Takes a connection in, or closes it. Package-private for tests that bring their own socket. */
  void admit(Socket socket) {
    if (!permits.tryAcquire()) {
      LOG.log(WARNING, "event=connection_refused reason=cap");
      discard(socket);
      return;
    }
    IssuerConnection connection = null;
    boolean started = false;
    long id = 0;
    try {
      // Frames are small and must not wait for each other.
      socket.setTcpNoDelay(true);
      synchronized (state) {
        if (!closing && (outage == Outage.NONE || outage == Outage.SILENT)) {
          id = ++lastId;
          connection =
              new IssuerConnection(id, socket, config, responder, silence, this::connectionEnded);
          LOG.log(INFO, "event=connect conn=" + id);
          connections.add(connection);
          connection.start();
          started = true;
        }
      }
      if (!started) {
        LOG.log(INFO, "event=connection_refused reason=outage");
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
          // Its reader, which would do the second, never ran.
          connection.close("not_started");
          connectionEnded(connection);
        }
      }
    }
  }

  private void connectionEnded(IssuerConnection connection) {
    // The permit first, so that whoever sees the registry shrink can connect.
    permits.release();
    connections.remove(connection);
  }

  private static void discard(Closeable socket) {
    try {
      socket.close();
    } catch (IOException e) {
      LOG.log(WARNING, "event=close_failed error=" + e.getClass().getSimpleName());
    }
  }
}
