package cardswitch.server.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.testcontainers.containers.Container.ExecResult;

/**
 * What the ops console asks the database, as the user it asks with (docs/design.md section 47):
 * each search has its index, and that user can read what the console shows and nothing else.
 */
@Timeout(60)
class ConsoleSearchTest {

  private static final Path SCRIPT = Path.of("..", "admin", "db", "console-reader.sql");
  private static final String USER = "console_reader";
  private static final String PASSWORD = "first password of the test";
  private static final String NOT_ALLOWED = "42501";

  /** The time of row n of {@code journal} is this and n seconds. */
  private static final OffsetDateTime START =
      OffsetDateTime.of(2026, 12, 24, 0, 0, 0, 0, ZoneOffset.UTC);

  private static final int ROWS = 10_000;

  private static final String LIST =
      "SELECT id, received_at, pan_masked, amount, currency, issuer_id, state, response_code"
          + " FROM journal WHERE ";
  private static final String NEWEST = " ORDER BY received_at DESC, id DESC LIMIT 51";
  private static final String ADVICES =
      "SELECT s.id, s.journal_id, j.state, s.issuer_id, j.pan_masked, j.amount, j.currency, s.state,"
          + " s.reason, s.attempts, s.refusals, s.next_attempt_at, s.response_code, s.created_at,"
          + " s.updated_at FROM saf s JOIN journal j ON j.id = s.journal_id"
          + " WHERE s.state = ? AND s.state <> 'DONE'";
  private static final String OLDEST = " ORDER BY s.created_at, s.id LIMIT 51";

  private static TestDatabase database;

  @BeforeAll
  @Timeout(120)
  static void fillADatabase() throws Exception {
    database = TestDatabase.create();
    Database.open(database.config().build()).close();
    fill();
    assertThat(makeUser(PASSWORD).getExitCode()).isZero();
  }

  /**
   * Of 100 payments 93 are approved, as on a normal day. The queue is long, as after an outage: a
   * short one would hide a plan that reads the whole table (lesson L61).
   */
  private static void fill() throws SQLException {
    database.run(
        """
        INSERT INTO issuer VALUES ('BANK_A', '127.0.0.1', 9001), ('BANK_B', '127.0.0.1', 9002);

        INSERT INTO journal (acquirer_id, stan, transmitted_at, state, pan_masked, pan_ciphertext,
          pan_hash, pan_key_version, processing_code, amount, currency, local_time, local_date, rrn,
          terminal_id, merchant_id, issuer_id, issuer_stan, issuer_transmitted_at, response_code,
          auth_code, received_at, updated_at)
        SELECT lpad((n % 3)::text, 11, '0'), lpad(n::text, 6, '0'), at, state,
          '999999' || repeat('*', 6) || lpad((n * 7919 % 10000)::text, 4, '0'),
          decode(repeat('00', 44), 'hex'), decode(repeat('00', 32), 'hex'), 1, '000000', n, '840',
          '150817', '1223', 'REF' || lpad(n::text, 9, '0'), 'TERM0001', 'SAMPLE MERCHANT',
          CASE WHEN n % 2 = 0 THEN 'BANK_A' ELSE 'BANK_B' END, lpad(n::text, 6, '0'), at,
          CASE state WHEN 'FORWARDED' THEN NULL WHEN 'APPROVED' THEN '00' WHEN 'DECLINED' THEN '05'
            WHEN 'REFUSED' THEN '91' ELSE '68' END,
          CASE state WHEN 'APPROVED' THEN 'A1B2C3' END, at, at
        FROM (
          SELECT n, timestamptz '2026-12-24 00:00:00Z' + n * interval '1 second' AS at,
            CASE WHEN n > 9990 THEN 'FORWARDED' WHEN n % 100 < 93 THEN 'APPROVED'
              WHEN n % 100 < 97 THEN 'DECLINED' WHEN n % 100 = 97 THEN 'REFUSED'
              WHEN n % 1000 = 98 THEN 'TIMED_OUT' ELSE 'REVERSED' END AS state
          FROM generate_series(1, 10000) n) rows
        ORDER BY n;

        INSERT INTO journal_event (journal_id, at, event, from_state, to_state)
        SELECT id, received_at, event, NULL, state
        FROM journal, (VALUES ('received'), ('state_changed')) events (event) ORDER BY id;

        INSERT INTO reversal (acquirer_id, stan, transmitted_at, journal_id, received_at)
        SELECT acquirer_id, stan, transmitted_at, id, received_at FROM journal WHERE id <= 2000;

        INSERT INTO saf (journal_id, issuer_id, state, reason, stan, transmitted_at, attempts,
          refusals, next_attempt_at, response_code, created_at, updated_at)
        SELECT id, issuer_id, state, 'timeout', stan, received_at, 10, refusals, received_at, code,
          received_at, received_at
        FROM (
          SELECT id, issuer_id, stan, received_at,
            CASE WHEN id % 500 = 0 THEN 'DEAD_LETTER' WHEN id % 10 = 0 THEN 'DONE' ELSE 'PENDING' END
              AS state,
            CASE WHEN id % 500 = 0 THEN 10 ELSE 0 END AS refusals,
            CASE WHEN id % 500 = 0 THEN '96' WHEN id % 10 = 0 THEN '00' END AS code
          FROM journal WHERE id <= 5000) advices
        ORDER BY id;
        """);
    database.run("ANALYZE");
    assertThat(database.rows("SELECT count(*) AS n FROM journal").getFirst().get("n"))
        .isEqualTo(String.valueOf(ROWS));
  }

  private static ExecResult makeUser(String password) throws Exception {
    return database.psql(SCRIPT, Map.of("CONSOLE_DB_PASSWORD", password));
  }

  private static Connection connect() throws SQLException {
    return database.connect(USER, PASSWORD);
  }

  /**
   * One question of the console.
   *
   * @param index what its plan must use
   */
  private record Search(String name, String index, String sql, List<Object> values) {

    static Search of(String name, String index, String sql, Object... values) {
      return new Search(name, index, sql, List.of(values));
    }

    @Override
    public String toString() {
      return name;
    }
  }

  private static OffsetDateTime at(int row) {
    return START.plusSeconds(row);
  }

  static Stream<Search> searches() {
    return Stream.of(
        Search.of("newest", "journal_received", LIST + "true" + NEWEST),
        Search.of(
            "next page",
            "journal_received",
            LIST + "(received_at, id) < (?, ?)" + NEWEST,
            at(5000),
            5000L),
        Search.of(
            "time range",
            "journal_received",
            LIST + "received_at >= ? AND received_at < ?" + NEWEST,
            at(3000),
            at(3100)),
        Search.of("rrn", "journal_rrn", LIST + "rrn = ?" + NEWEST, "REF000004711"),
        Search.of("stan", "journal_idempotency_key", LIST + "stan = ?" + NEWEST, "004711"),
        Search.of(
            "last 4 digits", "journal_last4", LIST + "right(pan_masked, 4) = ?" + NEWEST, "7919"),
        Search.of("a common state", "journal_state", LIST + "state = ?" + NEWEST, "DECLINED"),
        Search.of("a rare state", "journal_state", LIST + "state = ?" + NEWEST, "TIMED_OUT"),
        Search.of("unfinished", "journal_unfinished", LIST + "state = ?" + NEWEST, "FORWARDED"),
        Search.of("approved", "journal_received", LIST + "state = ?" + NEWEST, "APPROVED"),
        Search.of("a code", "journal_code", LIST + "response_code = ?" + NEWEST, "91"),
        Search.of("code 00", "journal_received", LIST + "response_code = ?" + NEWEST, "00"),
        Search.of(
            "state, last 4 digits and range",
            "journal_last4",
            LIST
                + "state = ? AND right(pan_masked, 4) = ? AND received_at >= ? AND received_at < ?"
                + NEWEST,
            "APPROVED",
            "7919",
            at(1),
            at(9000)),
        Search.of(
            "one transaction",
            "journal_pkey",
            "SELECT id, acquirer_id, stan, transmitted_at, state, pan_masked, processing_code,"
                + " amount, currency, local_time, local_date, rrn, terminal_id, merchant_id,"
                + " issuer_id, issuer_stan, issuer_transmitted_at, response_code, auth_code,"
                + " received_at, updated_at FROM journal WHERE id = ?",
            4711L),
        Search.of(
            "its advice",
            "saf_journal_key",
            "SELECT state, reason, attempts, refusals, next_attempt_at, response_code, created_at,"
                + " updated_at FROM saf WHERE journal_id = ?",
            4711L),
        Search.of(
            "its trail",
            "journal_event_journal",
            "SELECT id, at, event, from_state, to_state, detail FROM journal_event"
                + " WHERE journal_id = ? ORDER BY id LIMIT 201",
            4711L),
        Search.of(
            "its reversals",
            "reversal_journal",
            "SELECT stan, transmitted_at, received_at FROM reversal WHERE journal_id = ?"
                + " ORDER BY id LIMIT 20",
            1234L),
        Search.of("advices that wait", "saf_waiting", ADVICES + OLDEST, "PENDING"),
        Search.of(
            "more advices that wait",
            "saf_waiting",
            ADVICES + " AND (s.created_at, s.id) > (?, ?)" + OLDEST,
            "PENDING",
            at(2000),
            2000L),
        Search.of("dead letters", "saf_waiting", ADVICES + OLDEST, "DEAD_LETTER"));
  }

  @ParameterizedTest
  @MethodSource("searches")
  void eachSearch_usesItsIndex_andNoSequentialScan(Search search) throws Exception {
    try (Connection connection = connect()) {
      assertThat(lines(connection, search.sql(), search.values())).as("rows found").isNotEmpty();

      String plan =
          String.join("\n", lines(connection, "EXPLAIN " + search.sql(), search.values()));

      assertThat(plan).contains(" " + search.index() + " ").doesNotContain("Seq Scan");
    }
  }

  /** The first column of each row. */
  private static List<String> lines(Connection connection, String sql, List<Object> values)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < values.size(); i++) {
        statement.setObject(i + 1, values.get(i));
      }
      try (ResultSet rows = statement.executeQuery()) {
        Stream.Builder<String> lines = Stream.builder();
        while (rows.next()) {
          lines.add(rows.getString(1));
        }
        return lines.build().toList();
      }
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
                  lines(connection, "SHOW default_transaction_read_only", List.of()).getFirst(),
                  lines(connection, "SHOW statement_timeout", List.of()).getFirst(),
                  lines(connection, "SHOW lock_timeout", List.of()).getFirst(),
                  lines(connection, "SHOW plan_cache_mode", List.of()).getFirst()))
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
      assertThatThrownBy(ConsoleSearchTest::connect)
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
