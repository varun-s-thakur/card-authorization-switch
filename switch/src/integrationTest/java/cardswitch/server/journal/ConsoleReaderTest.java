package cardswitch.server.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.testcontainers.containers.Container.ExecResult;

/**
 * What the database user of the ops console can do (docs/design.md section 47): it reads what the
 * console shows and nothing else. That its searches have their indexes is tested in {@code admin},
 * which holds their statements.
 */
@Timeout(60)
class ConsoleReaderTest {

  private static final Path SCRIPT = Path.of("..", "admin", "db", "console-reader.sql");
  private static final String USER = "console_reader";
  private static final String PASSWORD = "first password of the test";
  private static final String NOT_ALLOWED = "42501";

  private static TestDatabase database;

  @BeforeAll
  @Timeout(120)
  static void makeADatabase() throws Exception {
    database = TestDatabase.create();
    Database.open(database.config().build()).close();
    assertThat(makeUser(PASSWORD).getExitCode()).isZero();
  }

  private static ExecResult makeUser(String password) throws Exception {
    return database.psql(SCRIPT, Map.of("CONSOLE_DB_PASSWORD", password));
  }

  private static Connection connect() throws SQLException {
    return database.connect(USER, PASSWORD);
  }

  private static String setting(Connection connection, String name) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("SHOW " + name)) {
      assertThat(rows.next()).isTrue();
      return rows.getString(1);
    }
  }

  private static void execute(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static void assertNotAllowed(Connection connection, String sql) {
    assertThatThrownBy(() -> execute(connection, sql))
        .as(sql)
        .isInstanceOfSatisfying(
            PSQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(NOT_ALLOWED));
  }

  /**
   * Each beside a neighbour that differs only in the column, so the refusal has no other reason.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "SELECT pan_ciphertext FROM journal LIMIT 1",
        "SELECT pan_hash FROM journal LIMIT 1",
        "SELECT pan_key_version FROM journal LIMIT 1",
        "SELECT id FROM journal WHERE pan_hash = decode('00', 'hex')",
        "SELECT * FROM journal LIMIT 1",
        "SELECT host FROM issuer",
        "SELECT port FROM issuer",
        "SELECT id FROM route",
        "SELECT nextval('issuer_stan_seq')",
      })
  void whatTheConsoleDoesNotShow_cantBeRead(String sql) throws Exception {
    try (Connection connection = connect()) {
      execute(connection, "SELECT pan_masked FROM journal LIMIT 1");
      execute(connection, "SELECT id FROM issuer");
      // The sequence would be refused as a write otherwise.
      execute(connection, "SET default_transaction_read_only = off");

      assertNotAllowed(connection, sql);
    }
  }

  /** The rights refuse it, not the setting: that one is off here. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "UPDATE saf SET state = 'DONE', response_code = '00'",
        "UPDATE journal SET amount = 0",
        "INSERT INTO journal_event (journal_id, at, event) VALUES (1, now(), 'requeued')",
        "DELETE FROM reversal",
        "TRUNCATE saf",
        "CREATE TABLE mine (id bigint)",
        "CREATE TEMPORARY TABLE mine (id bigint)",
        "DROP INDEX journal_received",
      })
  void nothing_canBeChanged(String sql) throws Exception {
    try (Connection connection = connect()) {
      execute(connection, "SET default_transaction_read_only = off");
      execute(connection, "SELECT * FROM saf LIMIT 1");
      execute(connection, "SELECT * FROM journal_event LIMIT 1");
      execute(connection, "SELECT * FROM reversal LIMIT 1");

      assertNotAllowed(connection, sql);
    }
  }

  @Test
  void theUser_hasItsLimits() throws Exception {
    try (Connection connection = connect()) {
      assertThat(
              List.of(
                  setting(connection, "default_transaction_read_only"),
                  setting(connection, "statement_timeout"),
                  setting(connection, "lock_timeout"),
                  setting(connection, "plan_cache_mode")))
          .containsExactly("on", "5s", "2s", "force_custom_plan");
    }
    assertThat(
            database.rows(
                "SELECT rolcanlogin, rolsuper, rolcreatedb, rolcreaterole, rolreplication,"
                    + " rolbypassrls, rolconnlimit FROM pg_roles WHERE rolname = '"
                    + USER
                    + "'"))
        .containsExactly(
            Map.of(
                "rolcanlogin", "t",
                "rolsuper", "f",
                "rolcreatedb", "f",
                "rolcreaterole", "f",
                "rolreplication", "f",
                "rolbypassrls", "f",
                "rolconnlimit", "10"));
  }

  /**
   * A second run sets the new password and takes away a right to a table that was given by hand.
   */
  @Test
  void theScript_canRunAgain() throws Exception {
    database.run("GRANT SELECT (pan_hash), UPDATE ON journal TO " + USER);
    try (Connection connection = connect()) {
      execute(connection, "SELECT pan_hash FROM journal LIMIT 1");
    }
    try {
      ExecResult second = makeUser("second password of the test");
      assertThat(second.getExitCode()).as(second.getStderr()).isZero();

      try (Connection connection = database.connect(USER, "second password of the test")) {
        execute(connection, "SELECT pan_masked FROM journal LIMIT 1");
        assertNotAllowed(connection, "SELECT pan_hash FROM journal LIMIT 1");
        execute(connection, "SET default_transaction_read_only = off");
        assertNotAllowed(connection, "UPDATE journal SET amount = 0");
      }
      assertThatThrownBy(ConsoleReaderTest::connect)
          .as("the old password")
          .isInstanceOfSatisfying(
              PSQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("28P01"));
    } finally {
      assertThat(makeUser(PASSWORD).getExitCode()).isZero();
    }
  }

  @Test
  void withoutAPassword_theScriptStopsWithAMessage_andChangesNothing() throws Exception {
    ExecResult empty = makeUser("");
    ExecResult missing = database.psql(SCRIPT, Map.of());

    for (ExecResult result : List.of(empty, missing)) {
      assertThat(result.getExitCode()).isNotZero();
      assertThat(result.getStderr()).contains("set CONSOLE_DB_PASSWORD");
    }
    connect().close();
  }
}
