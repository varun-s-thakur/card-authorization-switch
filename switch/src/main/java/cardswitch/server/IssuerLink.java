package cardswitch.server;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.INFO;
import static java.lang.System.Logger.Level.WARNING;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.server.Connection.CloseReason;
import cardswitch.server.journal.TransmissionTime;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Clock;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.function.LongSupplier;

/**
 * The link to one issuer: one connection at a time, made again whenever it ends (docs/design.md
 * section 24). A virtual thread of its own connects, sends an echo when the link has been silent,
 * and waits for the end of the connection. It never touches the socket of a running connection.
 */
final class IssuerLink implements AutoCloseable {

  /** Options set on each socket before it connects, for tests. */
  @FunctionalInterface
  interface SocketSetup {
    void apply(Socket socket) throws IOException;
  }

  /** What the links of all issuers share. */
  record Shared(
      IssuerLinkConfig config,
      Clock clock,
      LongSupplier connectionIds,
      SocketSetup socketSetup,
      ConnectionThreads threads,
      WriteWatchdog watchdog) {}

  /** One connection and the requests that wait on it. */
  private final class Session implements Connection.CloseListener {

    private final long id = shared.connectionIds().getAsLong();
    private final InFlight.Requests requests = inFlight.newConnection();
    private final CountDownLatch ended = new CountDownLatch(1);
    private final Connection connection;

    private Session(Socket socket) throws IOException {
      this.connection =
          new Connection(
              id,
              socket,
              shared.config().connectionLimits(),
              new IssuerHandler(requests),
              shared.watchdog(),
              this);
    }

    /** No answer is read from here on, so the waits end now and not when the socket closes. */
    @Override
    public void draining(Connection closing) {
      if (closing.closeReason().equals(Optional.of(CloseReason.PEER_CLOSED))) {
        // The issuer can't answer any more, so the requests still in the queue must not go out.
        closing.closeNow(CloseReason.PEER_CLOSED);
      }
      requests.linkLost();
    }

    @Override
    public void closed(Connection closed) {
      requests.linkLost();
      ended.countDown();
    }
  }

  private static final System.Logger LOG = System.getLogger(IssuerLink.class.getName());
  private static final int LARGEST_STAN = 999_999;

  private final IssuerAddress issuer;
  private final Shared shared;
  private final InFlight inFlight;

  // close() counts the latch down first and reads the two fields below second. The link thread
  // sets each field first and looks at the latch second. So one of the two always closes it.
  private final CountDownLatch stopping = new CountDownLatch(1);
  private volatile Optional<Socket> connecting = Optional.empty();
  // The latest connection. It stays here after its end, when it gives no more places.
  private volatile Optional<Session> session = Optional.empty();

  // Touched by the link thread only.
  private int failedConnects;
  private int lastEchoStan;

  IssuerLink(IssuerAddress issuer, Shared shared) {
    this.issuer = issuer;
    this.shared = shared;
    this.inFlight = new InFlight(shared.config().maxInFlight());
  }

  /** Starts to connect. Returns at once. */
  void start() {
    shared.threads().start(this::run);
  }

  /**
   * Takes one of the issuer's places in flight, on the connection that is open now. Never waits.
   *
   * @return empty if the link is down or no place is free
   */
  Optional<InFlight.Place> tryAcquire() {
    return session.flatMap(open -> open.requests.tryAcquire(open.connection::send));
  }

  /**
   * Takes the place that is kept for reversal advices. Never waits.
   *
   * @return empty if the link is down or the place is taken
   */
  Optional<InFlight.Place> tryAcquireAdvice() {
    return session.flatMap(open -> open.requests.tryAcquireAdvice(open.connection::send));
  }

  /**
   * Closes the connection, which ends every wait for an answer, and makes no other. Returns at
   * once; {@link IssuerLinks#close()} waits for the threads.
   */
  @Override
  public void close() {
    stopping.countDown();
    session.ifPresent(open -> open.connection.closeNow(CloseReason.SHUTDOWN));
    // Ends a connect under way.
    connecting.ifPresent(this::discard);
  }

  int freePlaces() {
    return inFlight.freePlaces();
  }

  int freeAdvicePlaces() {
    return inFlight.freeAdvicePlaces();
  }

  private boolean isStopping() {
    return stopping.getCount() == 0;
  }

  private void run() {
    Thread.currentThread().setName("issuer-" + issuer.id() + "-link");
    try {
      do {
        connectAndRun();
      } while (!stopping.await(shared.config().reconnectPause().toNanos(), NANOSECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** One connection, from the connect until it has ended. */
  private void connectAndRun() throws InterruptedException {
    Socket socket = new Socket();
    Optional<Session> opened = Optional.empty();
    try {
      connecting = Optional.of(socket);
      if (isStopping()) {
        return;
      }
      // Frames are small and must not wait for each other.
      socket.setTcpNoDelay(true);
      shared.socketSetup().apply(socket);
      // The timeout does not cover the lookup of a host name, which has only the system's limit.
      socket.connect(
          new InetSocketAddress(issuer.host(), issuer.port()),
          Math.toIntExact(shared.config().connectTimeout().toMillis()));
      Session next = new Session(socket);
      opened = Optional.of(next);
      session = opened;
      if (isStopping()) {
        return;
      }
      next.connection.start(shared.threads());
      failedConnects = 0;
      LOG.log(INFO, "event=link_up issuer=" + issuer.id() + " conn=" + next.id);
      keepAlive(next);
    } catch (IOException e) {
      connectFailed(e);
    } catch (RuntimeException | OutOfMemoryError e) {
      // The link goes on: a new connection starts clean. An OutOfMemoryError is what a thread that
      // can't be started looks like. At shutdown it is normal, as no more threads are started then.
      LOG.log(
          isStopping() ? DEBUG : ERROR,
          "event=bug issuer=" + issuer.id() + " error=" + e.getClass().getName());
    } finally {
      // Does nothing to a connection that has ended by itself.
      CloseReason why = isStopping() ? CloseReason.SHUTDOWN : CloseReason.BUG;
      opened.ifPresentOrElse(ended -> ended.connection.closeNow(why), () -> discard(socket));
    }
  }

  /** Returns when the connection has ended. Until then, sends an echo after each silence. */
  private void keepAlive(Session open) throws InterruptedException {
    long echoAfter = shared.config().echoAfter().toNanos();
    long wait;
    do {
      wait = echoAfter - open.connection.nanosSinceLastSend();
      if (wait <= 0) {
        IsoMessage echo = nextEcho();
        open.requests.expectAnswerTo(echo);
        // Whether it was sent makes no difference here: if not, the connection is closing.
        var _ = open.connection.send(echo);
        wait = echoAfter;
      }
    } while (!open.ended.await(wait, NANOSECONDS));
  }

  /** Numbered apart from the requests: an 0810 can't be taken for an 0110. */
  private IsoMessage nextEcho() {
    lastEchoStan = lastEchoStan % LARGEST_STAN + 1;
    return IsoMessage.builder(Mti.NETWORK_REQUEST)
        .set(Field.TRANSMISSION_DATE_TIME, TransmissionTime.format(shared.clock().instant()))
        .set(Field.STAN, String.format(Locale.ROOT, "%06d", lastEchoStan))
        .set(Field.NETWORK_MANAGEMENT_CODE, MessageChecks.ECHO_TEST)
        .build();
  }

  /** An issuer that is away is tried every second, so only the first failure is a warning. */
  private void connectFailed(IOException e) {
    if (isStopping()) {
      return;
    }
    failedConnects++;
    LOG.log(
        failedConnects == 1 ? WARNING : DEBUG,
        "event=link_connect_failed issuer="
            + issuer.id()
            + " error="
            + e.getClass().getSimpleName());
  }

  private void discard(Socket socket) {
    try {
      socket.close();
    } catch (IOException e) {
      LOG.log(
          WARNING,
          "event=close_failed issuer=" + issuer.id() + " error=" + e.getClass().getSimpleName());
    }
  }
}
