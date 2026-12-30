package cardswitch.server;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.WARNING;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import cardswitch.server.card.PanKeys;
import cardswitch.server.card.PanVault;
import cardswitch.server.journal.Database;
import cardswitch.server.journal.DatabaseConfig;
import cardswitch.server.journal.DatabaseException;
import cardswitch.server.journal.Journal;
import cardswitch.server.journal.SafStore;
import cardswitch.server.routing.RouteListener;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The whole switch: database, routes, issuer links, SAF workers, sweep, metrics and acquirer port,
 * started in this order and stopped in the opposite one (docs/design.md sections 27 and 39). The
 * port opens last, so no request arrives before everything it needs is there.
 */
final class SwitchServer implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(SwitchServer.class.getName());

  private static final String READ_ISSUERS = "SELECT id, host, port FROM issuer ORDER BY id";

  /** Each issuer costs threads and a connection. */
  static final int MOST_ISSUERS = 64;

  /**
   * For the metrics, the sweep, the workers, the links, the route listener and the pool, after the
   * acquirer port.
   */
  private static final Duration PARTS_WAIT = Duration.ofSeconds(2);

  private final Database database;
  private final RouteListener routes;
  private final IssuerLinks links;
  private final SafWorkers safWorkers;
  private final JournalSweep sweep;
  private final AcquirerListener listener;
  private final MetricsServer metricsServer;
  private final AdviceQueueMonitor adviceQueue;
  private final AtomicBoolean closing = new AtomicBoolean();
  private final CountDownLatch closed = new CountDownLatch(1);

  private SwitchServer(
      Database database,
      RouteListener routes,
      IssuerLinks links,
      SafWorkers safWorkers,
      JournalSweep sweep,
      AcquirerListener listener,
      MetricsServer metricsServer,
      AdviceQueueMonitor adviceQueue) {
    this.database = database;
    this.routes = routes;
    this.links = links;
    this.safWorkers = safWorkers;
    this.sweep = sweep;
    this.listener = listener;
    this.metricsServer = metricsServer;
    this.adviceQueue = adviceQueue;
  }

  /**
   * Starts everything. Blocks until the port is open, which can take as long as a migration of the
   * database. It does not wait for the issuer links.
   *
   * @throws SwitchStartException if a part can't start. Those started before it are closed again
   */
  static SwitchServer open(
      SwitchConfig config,
      DatabaseConfig databaseConfig,
      PanKeys keys,
      IssuerLinkConfig linkConfig,
      Clock clock)
      throws SwitchStartException {
    // One counter for both sides: a conn in the log names one connection.
    AtomicLong connectionIds = new AtomicLong();
    Deque<Runnable> started = new ArrayDeque<>();
    boolean complete = false;
    try {
      SwitchMetrics metrics = new SwitchMetrics();
      Database database = Database.open(databaseConfig);
      started.push(database::close);
      database.publishPoolUse(metrics.registry());
      RouteListener routes = RouteListener.open(database);
      started.push(routes::close);
      List<IssuerAddress> issuers = issuers(database);
      List<String> issuerIds = issuers.stream().map(IssuerAddress::id).toList();
      IssuerLinks links =
          IssuerLinks.open(
              issuers,
              linkConfig,
              clock,
              connectionIds::incrementAndGet,
              metrics.answerTimes(issuerIds));
      started.push(links::close);
      Journal journal = new Journal(database, clock, linkConfig.answerTimeout());
      PanVault vault = new PanVault(keys);
      SafStore saf =
          new SafStore(
              database,
              journal,
              clock,
              linkConfig.adviceLimits(),
              () -> ThreadLocalRandom.current().nextDouble());
      List<SafWorker> workers = new ArrayList<>();
      for (String id : issuerIds) {
        IssuerLink link = links.get(id).orElseThrow();
        SafWorker worker = new SafWorker(id, link::tryAcquireAdvice, saf, vault, linkConfig);
        metrics.issuer(link, worker);
        workers.add(worker);
      }
      SafWorkers safWorkers = SafWorkers.start(workers);
      started.push(safWorkers::close);
      JournalSweep sweep = JournalSweep.start(journal, config.sweepLimits());
      started.push(sweep::close);
      RequestsInHand inHand = new RequestsInHand(RequestsInHand.COPY_WAIT);
      AuthorizationHandler authorizations =
          new AuthorizationHandler(
              routes::issuerFor,
              issuer -> links.get(issuer).flatMap(IssuerLink::tryAcquire),
              journal,
              vault,
              inHand,
              clock,
              linkConfig.answerTimeout());
      AdviceQueueMonitor adviceQueue =
          AdviceQueueMonitor.start(saf::queues, config.metrics().queueReadPause());
      started.push(adviceQueue::close);
      metrics.adviceQueue(adviceQueue, issuerIds, clock);
      MetricsServer metricsServer = serve(config.metrics(), metrics);
      started.push(metricsServer::close);
      AcquirerListener listener =
          AcquirerListener.open(
              config,
              new AcquirerHandler(
                  clock,
                  metrics.timed(authorizations),
                  new ReversalHandler(journal, vault, inHand, ReversalHandler.TIME_FOR_ROUNDS)),
              connectionIds::incrementAndGet,
              socket -> {});
      started.push(listener::close);
      metrics.refusedConnections(listener::refusedConnections);
      complete = true;
      return new SwitchServer(
          database, routes, links, safWorkers, sweep, listener, metricsServer, adviceQueue);
    } catch (DatabaseException e) {
      throw new SwitchStartException(e.getMessage(), e);
    } catch (SQLException e) {
      // Without its text, which can quote the database.
      throw new SwitchStartException(
          "can't read the issuers and routes (sqlstate=" + e.getSQLState() + ")", e);
    } catch (IOException e) {
      throw new SwitchStartException(
          "can't listen on "
              + config.address().getHostAddress()
              + ":"
              + config.port()
              + ": "
              + e.getMessage(),
          e);
    } finally {
      if (!complete) {
        // The latest first. The program ends after this, whether the pool has closed by then or
        // not.
        if (!runWithin(PARTS_WAIT, () -> started.forEach(Runnable::run))) {
          LOG.log(WARNING, "event=parts_left_at_failed_start");
        }
      }
    }
  }

  private static MetricsServer serve(MetricsConfig config, SwitchMetrics metrics)
      throws SwitchStartException {
    try {
      return MetricsServer.open(config.address(), config.port(), metrics::scrape);
    } catch (IOException e) {
      throw new SwitchStartException(
          "can't serve metrics on "
              + config.address().getHostAddress()
              + ":"
              + config.port()
              + ": "
              + e.getMessage(),
          e);
    }
  }

  /** Read once: a new issuer, or a new address of one, needs a restart. */
  private static List<IssuerAddress> issuers(Database database)
      throws SQLException, SwitchStartException {
    List<IssuerAddress> issuers = new ArrayList<>();
    try (Connection connection = database.connection();
        PreparedStatement select = connection.prepareStatement(READ_ISSUERS);
        ResultSet rows = select.executeQuery()) {
      while (rows.next()) {
        if (issuers.size() == MOST_ISSUERS) {
          throw new SwitchStartException(
              "the issuer table has more than " + MOST_ISSUERS + " rows", null);
        }
        issuers.add(
            new IssuerAddress(rows.getString("id"), rows.getString("host"), rows.getInt("port")));
      }
    }
    return issuers;
  }

  /** The acquirer port. */
  int port() {
    return listener.port();
  }

  int metricsPort() {
    return metricsServer.port();
  }

  /**
   * Stops everything: first the acquirer port, which lets the messages in hand finish, then the
   * parts that these needed. Blocks for the drain timeout and about four seconds more at most. A
   * second caller waits for the first.
   */
  @Override
  public void close() {
    if (!closing.compareAndSet(false, true)) {
      awaitFirstCaller();
      return;
    }
    try {
      listener.close();
      if (!runWithin(PARTS_WAIT, this::closeParts)) {
        LOG.log(ERROR, "event=bug error=parts_left_at_shutdown");
      }
    } finally {
      closed.countDown();
    }
  }

  /**
   * True once no thread of the acquirer port, the metrics, the sweep, the workers, the links or the
   * listener is left.
   */
  boolean isTerminated() {
    return listener.isTerminated()
        && metricsServer.isTerminated()
        && adviceQueue.isTerminated()
        && sweep.isTerminated()
        && safWorkers.isTerminated()
        && links.isTerminated()
        && routes.isTerminated();
  }

  private void closeParts() {
    // First: it reads from all the others, and the drain that a scrape may have wanted to see is
    // over.
    metricsServer.close();
    adviceQueue.close();
    sweep.close();
    // Before the links: a worker that sees its link go would only log an advice as unanswered.
    safWorkers.close();
    links.close();
    routes.close();
    database.close();
  }

  /**
   * Runs something on a thread of its own and waits for it, but not for ever: a pool with a broken
   * connection can take half a minute to close. Nothing depends on the end of it, because every
   * step that counts is committed.
   *
   * @return false if it is still running at the limit, or if the wait was interrupted
   */
  static boolean runWithin(Duration limit, Runnable close) {
    Thread closer = Thread.ofPlatform().daemon(true).name("switch-close").start(close);
    try {
      return closer.join(limit);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private void awaitFirstCaller() {
    try {
      // The first one's own waits are all limited, so this one only needs to be longer.
      if (!closed.await(Duration.ofMinutes(1).toNanos(), NANOSECONDS)) {
        LOG.log(ERROR, "event=bug error=shutdown_did_not_end");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
