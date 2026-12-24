package cardswitch.server.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import cardswitch.server.Await;
import cardswitch.server.Logs;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.TimeZone;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The limits and checks of docs/design.md section 23. */
class DatabaseTest {

  private static TestDatabase server;

  @BeforeAll
  static void createDatabase() throws SQLException {
    server = TestDatabase.create();
  }

  @Test
  void session_hasTheLimits_andIsInUtc() throws Exception {
    try (Database database = Database.open(server.config().build());
        Connection connection = database.connection()) {
      assertLimits(connection);
      assertThat(show(connection, "TimeZone")).isEqualTo("UTC");
      assertThat(show(connection, "synchronous_commit")).isEqualTo("on");
      assertThat(connection.getAutoCommit()).isTrue();
    }
  }

  @Test
  void limitsInTheUrl_doNotReplaceOurs() throws Exception {
    String url =
        server.url() + "?socketTimeout=0&connectTimeout=0&options=-c%20statement_timeout=0";

    try (Database database = Database.open(server.config(url).build());
        Connection connection = database.connection()) {
      assertLimits(connection);
    }
  }

  @Test
  void jvmInAnotherZone_stillGivesUtcSessions() throws Exception {
    TimeZone before = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"));
    try (Database database = Database.open(server.config().build());
        Connection connection = database.connection()) {
      assertThat(show(connection, "TimeZone")).isEqualTo("UTC");
    } finally {
      TimeZone.setDefault(before);
    }
  }

  @Test
  void slowStatement_isCancelledByTheServer() throws Exception {
    DatabaseConfig config = server.config().statementTimeout(Duration.ofMillis(100)).build();
    try (Database database = Database.open(config);
        Connection connection = database.connection()) {
      SQLException cancelled =
          catchThrowableOfType(SQLException.class, () -> query(connection, "SELECT pg_sleep(60)"));

      assertThat(cancelled.getSQLState()).isEqualTo("57014");
      assertThat(query(connection, "SELECT 1")).as("the connection still works").isEqualTo("1");
    }
  }

  @Test
  void silentServer_isGivenUpByTheDriver() throws Exception {
    // The limit of the server is lifted by hand, so that only the driver's is left.
    DatabaseConfig config =
        server
            .config()
            .statementTimeout(Duration.ofMillis(500))
            .socketTimeout(Duration.ofSeconds(1))
            .build();
    try (Database database = Database.open(config);
        Connection connection = database.connection()) {
      TestDatabase.run(connection, "SET statement_timeout = 0");

      SQLException broken =
          catchThrowableOfType(SQLException.class, () -> query(connection, "SELECT pg_sleep(60)"));

      assertThat(broken.getSQLState()).startsWith("08");
    }
  }

  @Test
  void noFreeConnection_failsAfterTheWait() throws Exception {
    DatabaseConfig config =
        server.config().poolSize(1).connectionWait(Duration.ofMillis(250)).build();
    try (Database database = Database.open(config);
        Connection taken = database.connection()) {
      assertThat(taken.isValid(1)).isTrue();

      assertThatExceptionOfType(SQLTransientConnectionException.class)
          .isThrownBy(database::connection);
    }
  }

  @Test
  void errorText_doesNotQuoteTheRow() throws Exception {
    try (Database database = Database.open(server.config().build());
        Connection connection = database.connection()) {
      SQLException refused =
          catchThrowableOfType(
              SQLException.class,
              () -> TestDatabase.run(connection, "INSERT INTO issuer VALUES ('A', 'secret', 0)"));

      assertThat(refused.getMessage()).contains("issuer_port_range");
      assertThat(refused.getMessage()).doesNotContain("secret");
    }
  }

  @Test
  void commitsAreDurable_whateverTheDatabaseSays() throws Exception {
    TestDatabase careless = TestDatabase.create();
    careless.run(
        "DO $$ BEGIN EXECUTE format("
            + "'ALTER DATABASE %I SET synchronous_commit = off', current_database()); END $$");
    assertThat(careless.rows("SHOW synchronous_commit"))
        .as("a session that does not ask")
        .containsExactly(Map.of("synchronous_commit", "off"));

    try (Database database = Database.open(careless.config().build());
        Connection connection = database.connection()) {
      assertThat(show(connection, "synchronous_commit")).isEqualTo("on");
    }
  }

  @Test
  void databaseThatDoesNotExist_stopsTheStart_withTheSqlState() {
    DatabaseConfig config = server.config(server.url() + "_missing").build();

    assertThatExceptionOfType(DatabaseException.class)
        .isThrownBy(() -> Database.open(config))
        .withMessage("the migration of the database failed (sqlstate=3D000)");
  }

  @Test
  void schemaThatIsNotOurs_stopsTheStart() throws Exception {
    TestDatabase foreign = TestDatabase.create();
    foreign.run("CREATE TABLE journal (id int)");

    assertThatExceptionOfType(DatabaseException.class)
        .isThrownBy(() -> Database.open(foreign.config().build()))
        .withMessageStartingWith("the migration of the database failed");
  }

  @Test
  void migrationThatIsBlocked_isGivenUp_byTheServerToo() throws Exception {
    TestDatabase blocked = TestDatabase.create();
    Database.open(blocked.config().build()).close();
    DatabaseConfig config = blocked.config().migrationSocketTimeout(Duration.ofSeconds(1)).build();
    try (Connection holder = blocked.connect()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "LOCK TABLE flyway_schema_history");

      assertThatExceptionOfType(DatabaseException.class).isThrownBy(() -> Database.open(config));

      // The lock is still held: a session that nobody cancelled would wait for it for ever.
      Await.until("no session to wait", () -> blocked.waitingForALock() == 0);
    }
  }

  /** HikariCP logs through SLF4J. Its lines must reach the log of docs/design.md section 9. */
  @Test
  void linesOfThePool_reachOurLog() throws Exception {
    try (Logs logs = Logs.of(HikariDataSource.class)) {
      Database.open(server.config().build()).close();

      assertThat(logs.all()).anyMatch(line -> line.startsWith("journal - "));
    }
  }

  private static void assertLimits(Connection connection) throws SQLException {
    assertThat(show(connection, "statement_timeout")).isEqualTo("2s");
    assertThat(show(connection, "lock_timeout")).isEqualTo("1s");
    assertThat(connection.getNetworkTimeout()).as("socket timeout in ms").isEqualTo(5000);
  }

  private static String show(Connection connection, String setting) throws SQLException {
    return query(connection, "SHOW " + setting);
  }

  private static String query(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      result.next();
      return result.getString(1);
    }
  }
}
