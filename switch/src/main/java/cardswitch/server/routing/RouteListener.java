package cardswitch.server.routing;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.INFO;
import static java.lang.System.Logger.Level.WARNING;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import cardswitch.iso.Pan;
import cardswitch.server.journal.Database;
import cardswitch.server.routing.RouteTable.Route;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;

/**
 * Keeps the routes in memory and up to date (docs/design.md section 26). One platform thread has a
 * database connection of its own. It reads all routes after each connect, on each notification and
 * after a while without one, because a notification is only a hint and can be lost. While the
 * database is away, the last routes stay in use.
 */
public final class RouteListener implements AutoCloseable {

  /**
   * How often things happen. The defaults are those of docs/design.md section 19.
   *
   * @param readAfter the routes are read again when they are this old
   * @param notificationWait how long one wait for a notification may take. Never 0, which the
   *     driver takes as "for ever"
   * @param retryPause the wait before the next try, after the database could not be used
   */
  record Timing(Duration readAfter, Duration notificationWait, Duration retryPause) {

    static final Timing DEFAULTS =
        new Timing(Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(1));

    Timing {
      if (notificationWait.toMillis() < 1) {
        throw new IllegalArgumentException("notificationWait must be at least 1 ms");
      }
    }
  }

  private static final System.Logger LOG = System.getLogger(RouteListener.class.getName());

  private static final String LISTEN = "LISTEN route_changed";
  private static final String READ =
      "SELECT bin_low, bin_high, issuer_id FROM route ORDER BY bin_low";

  /** How long {@link #close()} waits for the thread, whose connection is closed by then. */
  private static final Duration STOP_WAIT = Duration.ofSeconds(1);

  private final Database database;
  private final Timing timing;
  private final Thread thread;

  // close() counts the latch down first and reads the connection second. The thread sets the
  // connection first and looks at the latch second. So one of the two always ends it.
  private final CountDownLatch stopping = new CountDownLatch(1);
  private volatile Optional<Connection> listening = Optional.empty();

  // Swapped as a whole, so a look-up sees the old routes or the new ones.
  private volatile RouteTable table = new RouteTable(List.of());

  // Touched by open() before the thread starts, and by the thread after that.
  private Optional<List<Route>> lastRead = Optional.empty();
  private long lastReadAt;
  private int failures;

  private RouteListener(Database database, Timing timing) {
    this.database = database;
    this.timing = timing;
    this.thread = Thread.ofPlatform().daemon(true).name("route-listener").unstarted(this::run);
  }

  /**
   * Reads the routes and starts to listen for changes. Blocks until the first read is done, within
   * the limits of the database. The database stays open when this is closed.
   *
   * @throws SQLException if the routes can't be read
   */
  public static RouteListener open(Database database) throws SQLException {
    return open(database, Timing.DEFAULTS);
  }

  static RouteListener open(Database database, Timing timing) throws SQLException {
    RouteListener listener = new RouteListener(database, timing);
    Connection first = database.ownConnection();
    boolean started = false;
    try {
      listener.listening = Optional.of(first);
      listener.listen(first);
      listener.thread.start();
      started = true;
    } finally {
      if (!started) {
        first.close();
      }
    }
    return listener;
  }

  /** The issuer of a card by the routes known now. Never blocks. */
  public Optional<String> issuerFor(Pan pan) {
    return table.issuerFor(pan);
  }

  /** Ends the thread and its connection. Blocks for about a second at most. */
  @Override
  public void close() {
    stopping.countDown();
    listening.ifPresent(RouteListener::abort);
    try {
      if (!thread.join(STOP_WAIT)) {
        LOG.log(ERROR, "event=bug error=route_listener_left_at_shutdown");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** True once the thread has ended. */
  public boolean isTerminated() {
    return !thread.isAlive();
  }

  private boolean isStopping() {
    return stopping.getCount() == 0;
  }

  private void run() {
    try {
      // The connection that open() made, and then a new one whenever it ends.
      do {
        try (Connection connection = connected()) {
          waitForChanges(connection);
        } catch (SQLException e) {
          failed(e);
        } catch (RuntimeException | OutOfMemoryError e) {
          // The routes in use stay, and the next try starts clean.
          LOG.log(ERROR, "event=bug error=" + e.getClass().getName() + " in=route_listener");
        } finally {
          listening = Optional.empty();
        }
      } while (!stopping.await(timing.retryPause().toNanos(), NANOSECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private Connection connected() throws SQLException {
    if (listening.isPresent()) {
      return listening.get();
    }
    Connection connection = database.ownConnection();
    boolean ready = false;
    try {
      listening = Optional.of(connection);
      // At shutdown the caller finds the latch down and ends without a wait.
      if (!isStopping()) {
        listen(connection);
      }
      ready = true;
      return connection;
    } finally {
      if (!ready) {
        connection.close();
      }
    }
  }

  /** Listens first and reads second, so that no change falls between the two. */
  private void listen(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(LISTEN);
    }
    read(connection);
  }

  private void waitForChanges(Connection connection) throws SQLException {
    PGConnection notifying = connection.unwrap(PGConnection.class);
    int wait = Math.toIntExact(timing.notificationWait().toMillis());
    while (!isStopping()) {
      PGNotification[] changes = notifying.getNotifications(wait);
      boolean changed = changes != null && changes.length > 0;
      if (changed || System.nanoTime() - lastReadAt >= timing.readAfter().toNanos()) {
        read(connection);
      }
    }
  }

  private void read(Connection connection) throws SQLException {
    List<Route> routes = new ArrayList<>();
    try (PreparedStatement select = connection.prepareStatement(READ);
        ResultSet rows = select.executeQuery()) {
      while (rows.next()) {
        routes.add(
            new Route(
                rows.getInt("bin_low"), rows.getInt("bin_high"), rows.getString("issuer_id")));
      }
    }
    table = new RouteTable(routes);
    lastReadAt = System.nanoTime();
    failures = 0;
    if (!lastRead.equals(Optional.of(routes))) {
      // With no route at all every card gets a 91, which is allowed but rarely meant.
      LOG.log(routes.isEmpty() ? WARNING : INFO, "event=routes_read count=" + routes.size());
      lastRead = Optional.of(List.copyOf(routes));
    }
  }

  /** The last routes stay in use. Tried every second, so only the first failure is a warning. */
  private void failed(SQLException e) {
    if (isStopping()) {
      return;
    }
    failures++;
    LOG.log(
        failures == 1 ? WARNING : DEBUG,
        "event=route_refresh_failed sqlstate="
            + Objects.requireNonNullElse(e.getSQLState(), "none")
            + " error="
            + e.getClass().getSimpleName());
  }

  /** Closes the socket under the thread. A normal close would wait for its turn. */
  private static void abort(Connection connection) {
    try {
      connection.abort(Runnable::run);
    } catch (SQLException e) {
      // The thread still sees the latch, a second later.
      LOG.log(WARNING, "event=close_failed error=" + e.getClass().getSimpleName());
    }
  }
}
