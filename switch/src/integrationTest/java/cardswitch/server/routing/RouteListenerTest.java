package cardswitch.server.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import cardswitch.iso.Pan;
import cardswitch.iso.card.TestCards;
import cardswitch.server.Await;
import cardswitch.server.Logs;
import cardswitch.server.journal.Database;
import cardswitch.server.journal.TestDatabase;
import cardswitch.server.routing.RouteListener.Timing;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.logging.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The refresh of docs/design.md section 26, against a real PostgreSQL. */
@Timeout(60)
class RouteListenerTest {

  /** Longer than any test runs: a change that arrives came some other way. */
  private static final Duration NEVER = Duration.ofMinutes(5);

  private static final Duration SHORT = Duration.ofMillis(20);

  private static final String TO_BANK_A =
      "INSERT INTO route (bin_low, bin_high, issuer_id) VALUES (99000100, 99000199, 'BANK_A')";
  private static final String MOVE_TO_BANK_B = "UPDATE route SET issuer_id = 'BANK_B'";

  private static final Pan CARD = TestCards.deck("99000150", 1, 26).getFirst();

  private TestDatabase server;
  private Database database;
  private RouteListener routes;

  @BeforeEach
  void openDatabase() throws Exception {
    server = TestDatabase.create();
    database = Database.open(server.config().build());
    server.run(
        "INSERT INTO issuer VALUES ('BANK_A', '127.0.0.1', 9001), ('BANK_B', '127.0.0.1', 9002)");
  }

  @AfterEach
  void closeEverything() {
    if (routes != null) {
      routes.close();
      assertThat(routes.isTerminated()).as("the thread has ended").isTrue();
    }
    database.close();
  }

  private void open(Duration readAfter) throws SQLException {
    routes = RouteListener.open(database, new Timing(readAfter, SHORT, SHORT));
  }

  private void awaitIssuer(String issuer) {
    Await.until(
        "the card to go to " + issuer, () -> routes.issuerFor(CARD).equals(Optional.of(issuer)));
  }

  private static boolean isWaiting() {
    return Thread.getAllStackTraces().entrySet().stream()
        .filter(thread -> thread.getKey().getName().equals("route-listener"))
        .flatMap(thread -> Arrays.stream(thread.getValue()))
        .anyMatch(frame -> frame.getMethodName().equals("getNotifications"));
  }

  private int listening() {
    return server
        .rows(
            "SELECT pid FROM pg_stat_activity WHERE datname = current_database()"
                + " AND pid <> pg_backend_pid() AND query LIKE 'SELECT bin_low%'")
        .size();
  }

  @Test
  void theRoutes_areKnownAsSoonAsItIsOpen() throws Exception {
    server.run(TO_BANK_A);

    open(NEVER);

    assertThat(routes.issuerFor(CARD)).contains("BANK_A");
  }

  @Test
  void eachKindOfChange_arrivesByNotification() throws Exception {
    open(NEVER);
    assertThat(routes.issuerFor(CARD)).isEmpty();

    server.run(TO_BANK_A);
    awaitIssuer("BANK_A");
    server.run(MOVE_TO_BANK_B);
    awaitIssuer("BANK_B");
    server.run("DELETE FROM route");
    Await.until("the route to be gone", () -> routes.issuerFor(CARD).isEmpty());
    server.run(TO_BANK_A);
    awaitIssuer("BANK_A");
    server.run("TRUNCATE route");
    Await.until("the routes to be gone", () -> routes.issuerFor(CARD).isEmpty());
  }

  /** Two statements in one transaction: a card is never seen without an issuer in between. */
  @Test
  void aChangeInOneTransaction_isSeenAsAWhole() throws Exception {
    server.run(TO_BANK_A);
    open(SHORT);

    try (Connection connection = server.connect()) {
      connection.setAutoCommit(false);
      TestDatabase.run(connection, "DELETE FROM route");
      String before = lastReadOfTheListener();
      Await.until("another read", () -> !lastReadOfTheListener().equals(before));
      assertThat(routes.issuerFor(CARD)).as("before the commit").contains("BANK_A");
      TestDatabase.run(connection, TO_BANK_A.replace("BANK_A", "BANK_B"));
      connection.commit();
    }

    awaitIssuer("BANK_B");
  }

  private String lastReadOfTheListener() {
    return server
        .rows(
            "SELECT max(query_start) AS at FROM pg_stat_activity WHERE datname ="
                + " current_database() AND pid <> pg_backend_pid() AND query LIKE 'SELECT bin_low%'")
        .getFirst()
        .get("at");
  }

  @Test
  void aLostNotification_isMadeUpForByTheNextRead() throws Exception {
    server.run("ALTER TABLE route DISABLE TRIGGER route_changed");
    open(SHORT);

    server.run(TO_BANK_A);

    awaitIssuer("BANK_A");
  }

  /** Nobody listens when the change is made, and the read by age is switched off. */
  @Test
  void aChangeMadeWhileTheConnectionIsCut_isReadAfterTheReconnect() throws Exception {
    server.run(TO_BANK_A);
    open(NEVER);
    try (Connection admin = server.connect();
        Logs logs = Logs.of(RouteListener.class)) {
      // No new session until the change is made.
      server.allowConnections(false);
      TestDatabase.run(
          admin,
          "SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
              + " WHERE datname = current_database() AND pid <> pg_backend_pid()");
      Await.until(
          "the listener to notice",
          () -> !logs.lines(Level.WARNING, "event=route_refresh_failed ").isEmpty());
      TestDatabase.run(admin, MOVE_TO_BANK_B);
      assertThat(routes.issuerFor(CARD)).as("the last routes stay in use").contains("BANK_A");

      server.allowConnections(true);

      awaitIssuer("BANK_B");
      assertThat(logs.lines(Level.WARNING, "event=route_refresh_failed "))
          .as("warnings, however often it was tried")
          .hasSize(1);
    }
  }

  @Test
  void noRoutesAtAll_isAllowedWithAWarning() throws Exception {
    try (Logs logs = Logs.of(RouteListener.class)) {
      open(NEVER);

      assertThat(logs.all()).containsExactly("event=routes_read count=0");
      assertThat(logs.lines(Level.WARNING, "event=routes_read")).hasSize(1);
    }
  }

  @Test
  void routesThatCantBeRead_stopTheStart_andLeaveNoConnection() throws Exception {
    server.run("ALTER TABLE route RENAME TO elsewhere");

    assertThatExceptionOfType(SQLException.class).isThrownBy(() -> open(NEVER));

    Await.until("its session to be gone", () -> listening() == 0);
  }

  @Test
  void close_endsTheSession_alsoInTheMiddleOfAWait() throws Exception {
    routes = RouteListener.open(database, new Timing(NEVER, NEVER, NEVER));
    Await.until("the session to be there", () -> listening() == 1);
    Await.until("the thread to wait for a notification", RouteListenerTest::isWaiting);

    routes.close();

    assertThat(routes.isTerminated()).isTrue();
    Await.until("the session to be gone", () -> listening() == 0);
  }
}
