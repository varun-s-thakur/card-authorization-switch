package cardswitch.issuer;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.INFO;
import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.TestCards;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/** One simulated issuer on one port. Open until {@link #close()}. */
public final class IssuerSim implements AutoCloseable {

  /** The decision about one {@code 0100}. */
  public record Answered(String rrn, ResponseCode code) {}

  private static final System.Logger LOG = System.getLogger(IssuerSim.class.getName());

  private static final int BACKLOG = 16;
  private static final Duration ACCEPT_RETRY_PAUSE = Duration.ofMillis(100);
  private static final Duration CLOSE_WAIT = Duration.ofSeconds(2);

  private final IssuerSimConfig config;
  private final ServerSocket server;
  private final IssuerRules rules;
  private final Responder responder;
  private final Semaphore permits;
  // Capped by the permits: a connection is added with one and removed as it gives it back.
  private final Set<IssuerConnection> connections = ConcurrentHashMap.newKeySet();
  private final Thread acceptor;
  private final AtomicBoolean closing = new AtomicBoolean();
  // Only the accept thread touches it.
  private long lastId;

  private IssuerSim(IssuerSimConfig config, ServerSocket server) {
    this.config = config;
    this.server = server;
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
    this.acceptor = Thread.ofVirtual().name("issuer-accept").unstarted(this::accept);
  }

  /**
   * Makes the cards, listens and starts to accept.
   *
   * @throws IOException if the address can't be listened on
   */
  public static IssuerSim open(IssuerSimConfig config) throws IOException {
    ServerSocket server = new ServerSocket();
    boolean opened = false;
    try {
      server.bind(new InetSocketAddress(config.address(), config.port()), BACKLOG);
      IssuerSim sim = new IssuerSim(config, server);
      sim.acceptor.start();
      opened = true;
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

  /** The port listened on, which the system chose if the configured one was 0. */
  public int port() {
    return server.getLocalPort();
  }

  /** What a card has left; empty for a card this issuer does not have. */
  public OptionalLong balance(Pan card) {
    return rules.balance(card);
  }

  /** How many authorizations came that had come before. A correct switch causes none. */
  public long requestsSeenBefore() {
    return rules.requestsSeenBefore();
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
    if (!closing.compareAndSet(false, true)) {
      return;
    }
    try {
      server.close();
    } catch (IOException e) {
      LOG.log(WARNING, "event=close_failed error=" + e.getClass().getSimpleName());
    }
    long deadline = System.nanoTime() + CLOSE_WAIT.toNanos();
    boolean interrupted = false;
    try {
      // Once the accept loop has ended, no connection is added behind our back.
      if (!acceptor.join(CLOSE_WAIT)) {
        LOG.log(ERROR, "event=bug error=accept_did_not_end");
      }
    } catch (InterruptedException e) {
      interrupted = true;
    }
    // Also after an interrupt: a second close would do nothing.
    List<IssuerConnection> open = List.copyOf(connections);
    open.forEach(connection -> connection.close("shutdown"));
    try {
      for (IssuerConnection connection : open) {
        if (!connection.awaitEnd(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())))) {
          LOG.log(ERROR, "event=bug error=threads_left_at_shutdown");
        }
      }
    } catch (InterruptedException e) {
      interrupted = true;
    }
    LOG.log(INFO, "event=stop");
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /** {@code accept} is the one call without a timeout: closing the server socket ends it. */
  private void accept() {
    while (!closing.get()) {
      try {
        admit(server.accept());
      } catch (IOException e) {
        if (closing.get()) {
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

  private void admit(Socket socket) {
    if (!permits.tryAcquire()) {
      LOG.log(WARNING, "event=connection_refused reason=cap");
      discard(socket);
      return;
    }
    long id = ++lastId;
    IssuerConnection connection = null;
    boolean started = false;
    try {
      // Frames are small and must not wait for each other.
      socket.setTcpNoDelay(true);
      connection = new IssuerConnection(id, socket, config, responder, this::connectionClosed);
      connections.add(connection);
      LOG.log(INFO, "event=connect conn=" + id);
      connection.start();
      started = true;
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
          connection.close("not_started");
        }
      }
    }
  }

  private void connectionClosed(IssuerConnection connection) {
    // The permit first, so that whoever sees the registry shrink can connect.
    permits.release();
    connections.remove(connection);
  }

  private static void discard(Socket socket) {
    try {
      socket.close();
    } catch (IOException e) {
      LOG.log(WARNING, "event=close_failed error=" + e.getClass().getSimpleName());
    }
  }
}
