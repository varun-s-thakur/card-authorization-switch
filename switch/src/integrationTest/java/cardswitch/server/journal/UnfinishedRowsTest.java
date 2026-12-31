package cardswitch.server.journal;

import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.ResponseCode;
import cardswitch.server.Logs;
import cardswitch.server.TestClock;
import cardswitch.server.journal.InsertResult.Inserted;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The statement of the sweep, docs/design.md section 34, against a real PostgreSQL. */
class UnfinishedRowsTest {

  private static final Instant FORWARDED_AT = Instant.parse("2026-12-24T10:00:00Z");
  private static final Duration AGE = Duration.ofSeconds(60);
  private static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(10);

  private static TestDatabase server;
  private static Database database;

  private final TestClock clock = new TestClock(FORWARDED_AT);
  private final Journal journal = new Journal(database, clock, ANSWER_TIMEOUT);

  @BeforeAll
  static void openDatabase() throws Exception {
    server = TestDatabase.create();
    database = Database.open(server.config().build());
    server.run("INSERT INTO issuer VALUES ('BANK_A', '127.0.0.1', 9001)");
  }

  @AfterAll
  static void closeDatabase() {
    database.close();
  }

  @BeforeEach
  void startWithoutRows() throws Exception {
    server.run("TRUNCATE journal, journal_event, saf, reversal, settlement, settlement_item");
  }

  private long forwarded() {
    return ((Inserted) journal.insertForwarded(StoredRequests.next(), "BANK_A", FORWARDED_AT)).id();
  }

  private static Map<String, String> row(long id) {
    return server.rows("SELECT * FROM journal WHERE id = " + id).getFirst();
  }

  private static List<Map<String, String>> advices(long id) {
    return server.rows("SELECT * FROM saf WHERE journal_id = " + id);
  }

  private static SweepResult swept(int rows) {
    return new SweepResult.Swept(rows);
  }

  @Test
  void leftoverRow_isTimedOut_withItsAdviceAndItsEvent() {
    long id = forwarded();
    Map<String, String> expected = row(id);
    clock.advance(AGE.plusMillis(500));

    assertThat(journal.timeOutLeftOver(AGE, 100)).isEqualTo(swept(1));

    expected.put("state", "TIMED_OUT");
    expected.put("response_code", "68");
    expected.put("updated_at", "2026-12-24 10:01:00.5+00");
    assertThat(row(id)).isEqualTo(expected);
    assertThat(advices(id))
        .singleElement()
        .satisfies(advice ->
            assertThat(advice)
                .containsEntry("state", "PENDING")
                .containsEntry("reason", "recovered")
                .containsEntry("issuer_id", "BANK_A")
                .containsEntry("transmitted_at", "2026-12-24 10:01:00+00")
                .containsEntry("next_attempt_at", "2026-12-24 10:01:00.5+00")
                .containsEntry("attempts", "0"));
    assertThat(
            server.rows(
                "SELECT event, from_state, to_state, detail FROM journal_event WHERE journal_id = "
                    + id
                    + " ORDER BY id"))
        .last()
        .isEqualTo(
            Map.of(
                "event", "state_changed",
                "from_state", "FORWARDED",
                "to_state", "TIMED_OUT",
                "detail", "recovered"));
  }

  @Test
  void rowThatIsNotOldEnough_isLeftAlone() {
    long id = forwarded();
    clock.advance(AGE);

    assertThat(journal.timeOutLeftOver(AGE, 100)).isEqualTo(swept(0));
    assertThat(row(id)).containsEntry("state", "FORWARDED");

    clock.advance(Duration.ofMillis(1));
    assertThat(journal.timeOutLeftOver(AGE, 100)).isEqualTo(swept(1));
  }

  /** A sweep with a short age must not send an advice that overtakes its request either. */
  @Test
  void adviceOfAYoungRow_stillWaitsForTheIssuersTime() {
    long id = forwarded();
    clock.advance(Duration.ofSeconds(2));

    assertThat(journal.timeOutLeftOver(Duration.ofSeconds(1), 100)).isEqualTo(swept(1));

    assertThat(advices(id).getFirst()).containsEntry("next_attempt_at", "2026-12-24 10:00:10+00");
  }

  @Test
  void rowsThatHaveEnded_areLeftAlone() {
    for (JournalState state : List.of(JournalState.APPROVED, JournalState.REFUSED)) {
      boolean approved = state == JournalState.APPROVED;
      assertThat(
              journal.change(
                  forwarded(),
                  JournalState.FORWARDED,
                  state,
                  approved ? ResponseCode.APPROVED : ResponseCode.ISSUER_UNAVAILABLE,
                  approved ? Optional.of("A1B2C3") : Optional.empty()))
          .isEqualTo(new ChangeResult.Changed());
    }
    assertThat(journal.timeOut(forwarded(), ReversalReason.TIMEOUT))
        .isEqualTo(new ChangeResult.Changed());
    clock.advance(AGE.plusDays(1));

    assertThat(journal.timeOutLeftOver(AGE, 100)).isEqualTo(swept(0));
  }

  @Test
  void moreRowsThanTheLimit_areDoneOldestFirst() {
    List<Long> ids =
        Stream.generate(
                () -> {
                  clock.advance(Duration.ofMillis(1));
                  return forwarded();
                })
            .limit(5)
            .toList();
    clock.advance(AGE.plusSeconds(1));

    assertThat(journal.timeOutLeftOver(AGE, 2)).isEqualTo(swept(2));

    assertThat(ids.stream().map(id -> row(id).get("state")))
        .containsExactly("TIMED_OUT", "TIMED_OUT", "FORWARDED", "FORWARDED", "FORWARDED");
    assertThat(server.rows("SELECT DISTINCT stan FROM saf")).as("trace numbers").hasSize(2);
  }

  /** Somebody is just ending it. */
  @Test
  void lockedRow_isPassedBy_withoutAWait() throws Exception {
    long locked = forwarded();
    long free = forwarded();
    clock.advance(AGE.plusSeconds(1));
    try (Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "SELECT id FROM journal WHERE id = " + locked + " FOR UPDATE");

      assertThat(journal.timeOutLeftOver(AGE, 100)).isEqualTo(swept(1));

      holder.rollback();
    }
    assertThat(row(locked)).containsEntry("state", "FORWARDED");
    assertThat(row(free)).containsEntry("state", "TIMED_OUT");
    assertThat(journal.timeOutLeftOver(AGE, 100)).isEqualTo(swept(1));
  }

  /** One that can't get its advice holds up the others of that statement, and none is half done. */
  @Test
  void adviceThatCantBeQueued_leavesEveryRowAsItWas() throws Exception {
    long first = forwarded();
    long second = forwarded();
    clock.advance(AGE.plusSeconds(1));
    server.run("ALTER TABLE saf ADD CONSTRAINT test_refuses CHECK (journal_id <> " + second + ")");
    try (Logs logs = Logs.of(Journal.class)) {
      assertThat(journal.timeOutLeftOver(AGE, 100)).isEqualTo(new SweepResult.Failed());

      assertThat(logs.all())
          .containsExactly(
              "event=journal_failed step=sweep most=100 sqlstate=23514 error=PSQLException");
    } finally {
      server.run("ALTER TABLE saf DROP CONSTRAINT test_refuses");
    }

    assertThat(row(first)).containsEntry("state", "FORWARDED");
    assertThat(row(second)).containsEntry("state", "FORWARDED");
    assertThat(server.rows("SELECT * FROM saf")).isEmpty();
  }

  @Test
  void theSweep_usesItsIndex() throws Exception {
    long template = forwarded();
    try (Connection connection = server.connect()) {
      connection.setAutoCommit(false);
      // Enough finished rows that reading the whole table would cost more.
      TestDatabase.run(
          connection,
          """
          INSERT INTO journal (acquirer_id, stan, transmitted_at, state, pan_masked,
            pan_ciphertext, pan_hash, pan_key_version, processing_code, amount, currency,
            local_time, local_date, rrn, terminal_id, merchant_id, response_code, received_at,
            updated_at)
          SELECT acquirer_id, lpad(n::text, 6, '0'), transmitted_at - interval '1 day', 'REFUSED',
            pan_masked, pan_ciphertext, pan_hash, pan_key_version, processing_code, amount,
            currency, local_time, local_date, rrn, terminal_id, merchant_id, '91', received_at,
            updated_at
          FROM journal, generate_series(1, 5000) n WHERE id = %d
          """
              .formatted(template));
      TestDatabase.run(connection, "ANALYZE journal");
      StringBuilder plan = new StringBuilder();
      try (PreparedStatement explain =
          connection.prepareStatement("EXPLAIN " + Journal.TIME_OUT_LEFT_OVER)) {
        Object now = Journal.utc(clock.instant());
        Object[] values = {now, 100, now, 10.0, "recovered", now, now, now, now, now, "recovered"};
        for (int i = 0; i < values.length; i++) {
          explain.setObject(i + 1, values[i]);
        }
        try (ResultSet lines = explain.executeQuery()) {
          while (lines.next()) {
            plan.append(lines.getString(1)).append('\n');
          }
        }
      }
      connection.rollback();

      assertThat(plan.toString())
          .contains("journal_unfinished")
          .doesNotContain("Seq Scan on journal");
    }
  }
}
