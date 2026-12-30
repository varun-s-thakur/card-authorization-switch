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
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/**
 * The link to one issuer: one connection at a time, made again whenever it ends (docs/design.md
 * sections 24 and 35). A virtual thread of its own connects, sends the echoes, closes a connection
 * that answers none of them, and waits for its end. It never touches the socket of a running
 * connection. It is also the only one that logs that the issuer is up or down, so the two lines
 * can't change places; the reader thread is what makes the issuer up.
 */
final class IssuerLink implements AutoCloseable {

  /** Options set on each socket before it connects, for tests. */
  @FunctionalInterface
  interface SocketSetup {
    void apply(Socket socket) throws IOException;
  }

  /** Gets how long each purchase waited for its answer. Must not block. */
  @FunctionalInterface
  interface AnswerTimes {
    void record(String issuerId, long nanos);
  }

  /** Whether the issuer is up, and since when: one value, so that the two belong together. */
  record State(boolean up, Instant since) {}

  /** What the links of all issuers share. */
  record Shared(
      IssuerLinkConfig config,
      Clock clock,
      LongSupplier connectionIds,
      SocketSetup socketSetup,
      DoubleSupplier random,
      AnswerTimes answerTimes,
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
      if (closedFor(CloseReason.PEER_CLOSED)) {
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

    private boolean closedFor(CloseReason reason) {
      return connection.closeReason().equals(Optional.of(reason));
    }

    /** Until the socket is closed. An orderly close has a deadline of its own, so this ends. */
    private void awaitEnd() throws InterruptedException {
      boolean over;
      do {
        over =
            ended.await(shared.config().connectionLimits().drainTimeout().toNanos(), NANOSECONDS);
      } while (!over);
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
  // For the metrics. Replaced by the link thread only, where it logs issuer_up and issuer_down.
  private volatile State state;

  // Touched by the link thread only.
  private final ReconnectPauses pauses;
  // Since the issuer was last up.
  private int failedConnects;
  private int lastEchoStan;

  IssuerLink(IssuerAddress issuer, Shared shared) {
    this.issuer = issuer;
    this.shared = shared;
    this.inFlight =
        new InFlight(
            shared.config().maxInFlight(),
            shared.clock(),
            nanos -> shared.answerTimes().record(issuer.id(), nanos));
    this.state = new State(false, shared.clock().instant());
    this.pauses =
        new ReconnectPauses(
            shared.config().reconnectPause(),
            shared.config().longestReconnectPause(),
            shared.config().steadyAfter(),
            shared.random());
  }

  String issuerId() {
    return issuer.id();
  }

  /**
   * As the log says it. The issuer gets purchases a moment before it is up here, because the reader
   * thread makes it up. Down since the link was made until it is up for the first time.
   */
  State state() {
    return state;
  }

  /** When the issuer last gave a response that matched; empty before the first. */
  Optional<Instant> lastHeard() {
    return inFlight.lastMatch();
  }

  /** Purchases that hold one of the issuer's places now. */
  int requestsInFlight() {
    return inFlight.taken();
  }

  /** Purchases that got no answer in time, since the start. */
  long answerTimeouts() {
    return inFlight.timeouts();
  }

  /** Reversal advices that got no answer in time, since the start. */
  long adviceAnswerTimeouts() {
    return inFlight.adviceTimeouts();
  }

  /** Starts to connect. Returns at once. */
  void start() {
    shared.threads().start(this::run);
  }

  /**
   * Takes one of the issuer's places in flight, on the connection that is open now. Never waits.
   *
   * @return empty if the issuer is down or no place is free
   */
  Optional<InFlight.Place> tryAcquire() {
    return session.flatMap(open -> open.requests.tryAcquire(open.connection::send));
  }

  /**
   * Takes the place that is kept for reversal advices. Never waits.
   *
   * @return empty if the issuer is down or the place is taken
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
      Duration pause;
      do {
        connectAndRun();
        pause = pauses.next();
        LOG.log(DEBUG, "event=link_pause issuer=" + issuer.id() + " ms=" + pause.toMillis());
      } while (!stopping.await(pause.toNanos(), NANOSECONDS));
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
      LOG.log(DEBUG, "event=link_up issuer=" + issuer.id() + " conn=" + next.id);
      if (provesItself(next)) {
        runWhileUp(next);
      } else {
        next.awaitEnd();
        connectFailed(reasonOf(next));
      }
    } catch (IOException e) {
      connectFailed(e.getClass().getSimpleName());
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

  /**
   * An open connection says little, so the issuer has to answer an echo first. An answer that comes
   * just after the last wait has lost: the connection closes all the same, which is safe.
   *
   * @return true if an echo was answered, also if the connection has ended since
   */
  private boolean provesItself(Session open) throws InterruptedException {
    for (int missed = 0; missed < IssuerLinkConfig.MOST_MISSED_ECHOES; missed++) {
      sendEcho(open);
      if (open.requests.awaitProvenOrLost(shared.config().echoWait().toNanos())) {
        return open.requests.isProven();
      }
    }
    open.connection.closeNow(CloseReason.SILENT);
    // Such a late answer has made the issuer up for a moment, and a purchase may have gone out.
    // Asked after the close, because from then on no place is given.
    return open.requests.isProven();
  }

  /** From the first answered echo until the connection has ended. */
  private void runWhileUp(Session open) throws InterruptedException {
    long upSince = System.nanoTime();
    failedConnects = 0;
    String reason = "bug";
    try {
      state = new State(true, shared.clock().instant());
      LOG.log(INFO, "event=issuer_up issuer=" + issuer.id() + " conn=" + open.id);
      keepAlive(open);
      reason = open.closedFor(CloseReason.SILENT) ? "silent" : "link_lost";
    } finally {
      // Also after a fault, whose connection is about to be closed: the issuer must not stay up.
      if (!isStopping()) {
        state = new State(false, shared.clock().instant());
        LOG.log(
            WARNING,
            "event=issuer_down issuer=" + issuer.id() + " conn=" + open.id + " reason=" + reason);
      }
    }
    pauses.wasUpFor(Duration.ofNanos(System.nanoTime() - upSince));
    // An orderly close can take some seconds more. The pause must not start before its end.
    open.awaitEnd();
  }

  /**
   * Returns when the link is lost. Until then, sends an echo each time that nothing was heard for a
   * while, and closes the connection when three in a row changed nothing.
   */
  private void keepAlive(Session open) throws InterruptedException {
    long echoAfter = shared.config().echoAfter().toNanos();
    long echoWait = shared.config().echoWait().toNanos();
    int missed = 0;
    while (missed < IssuerLinkConfig.MOST_MISSED_ECHOES) {
      // Read before the echo goes out, so that whatever is heard from here on counts.
      long heard = open.requests.lastHeard();
      long wait = echoAfter - (System.nanoTime() - heard);
      boolean asks = wait <= 0;
      if (asks) {
        sendEcho(open);
        // Each echo gets its whole wait, also after a sleep of the machine.
        wait = echoWait;
      }
      if (open.requests.awaitLost(wait)) {
        return;
      }
      missed = asks && open.requests.lastHeard() == heard ? missed + 1 : 0;
    }
    // At once and not in order: what waits for the writer must not go out any more.
    open.connection.closeNow(CloseReason.SILENT);
  }

  private void sendEcho(Session open) {
    IsoMessage echo = nextEcho();
    open.requests.expectAnswerTo(echo);
    // Whether it was sent makes no difference here: if not, the connection is closing.
    var _ = open.connection.send(echo);
  }

  private static String reasonOf(Session ended) {
    return ended.connection.closeReason().orElse(CloseReason.BUG).name().toLowerCase(Locale.ROOT);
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

  /**
   * An issuer that is away is tried again and again, so only the first failure since it was up is a
   * warning. A connection that never answered an echo is a failure too.
   */
  private void connectFailed(String error) {
    if (isStopping()) {
      return;
    }
    failedConnects++;
    LOG.log(
        failedConnects == 1 ? WARNING : DEBUG,
        "event=link_connect_failed issuer=" + issuer.id() + " error=" + error);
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
