package cardswitch.server.journal;

import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.ResponseCode;
import cardswitch.server.Await;
import cardswitch.server.Logs;
import cardswitch.server.TestClock;
import cardswitch.server.journal.ClaimResult.Claimed;
import cardswitch.server.journal.ClaimResult.NothingDue;
import cardswitch.server.journal.InsertResult.Inserted;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The queue of docs/design.md section 31, against a real PostgreSQL. */
@Timeout(60)
class SafStoreTest {

  private static final Instant FORWARDED_AT = Instant.parse("2026-12-24T10:00:00Z");
  private static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration LEASE = Duration.ofSeconds(30);

  private static TestDatabase server;
  private static Database database;

  private final TestClock clock = new TestClock(FORWARDED_AT.plus(ANSWER_TIMEOUT));
  private final Journal journal = new Journal(database, clock, ANSWER_TIMEOUT);
  private final SafStore saf = new SafStore(database, journal, clock, LEASE);

  @BeforeAll
  static void openDatabase() throws Exception {
    server = TestDatabase.create();
    // Long limits: the races below hold a lock until both threads wait for it.
    database =
        Database.open(
            server
                .config()
                .lockTimeout(Duration.ofSeconds(30))
                .statementTimeout(Duration.ofSeconds(40))
                .socketTimeout(Duration.ofSeconds(50))
                .build());
    server.run(
        "INSERT INTO issuer VALUES ('BANK_A', '127.0.0.1', 9001), ('BANK_B', '127.0.0.1', 9002)");
    server.run(
        "CREATE FUNCTION refuse() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$");
  }

  @AfterAll
  static void closeDatabase() {
    database.close();
  }

  /** The queue is one for all tests, so each starts with none. */
  @AfterEach
  void emptyTheQueue() throws Exception {
    server.run("DROP TRIGGER IF EXISTS refuse ON journal");
    server.run("DELETE FROM saf");
  }

  private long timedOut(String issuer) {
    return timedOut(StoredRequests.next(), issuer);
  }

  private long timedOut(Authorization request, String issuer) {
    long id = ((Inserted) journal.insertForwarded(request, issuer, FORWARDED_AT)).id();
    assertThat(journal.timeOut(id, ReversalReason.TIMEOUT)).isEqualTo(new ChangeResult.Changed());
    return id;
  }

  private Advice claimed(String issuer) {
    ClaimResult result = saf.claim(issuer);
    assertThat(result).isInstanceOf(Claimed.class);
    return ((Claimed) result).advice();
  }

  private static Map<String, String> advice(long journalId) {
    return server.rows("SELECT * FROM saf WHERE journal_id = " + journalId).getFirst();
  }

  private static Map<String, String> journalRow(long id) {
    return server.rows("SELECT * FROM journal WHERE id = " + id).getFirst();
  }

  private static List<Map<String, String>> events(long id) {
    return server.rows(
        "SELECT event, from_state, to_state, detail FROM journal_event WHERE journal_id = "
            + id
            + " ORDER BY id");
  }

  @Test
  void claim_givesAllThatTheMessageNeeds_andCountsTheAttempt() {
    Authorization request = StoredRequests.next();
    long id = timedOut(request, "BANK_A");
    Map<String, String> row = journalRow(id);

    Advice advice = claimed("BANK_A");

    assertThat(advice.journalId()).isEqualTo(id);
    assertThat(advice.journalState()).isEqualTo(JournalState.TIMED_OUT);
    assertThat(advice.earlierAttempts()).isZero();
    assertThat(advice.stan())
        .isEqualTo(advice(id).get("stan"))
        .isNotEqualTo(row.get("issuer_stan"));
    assertThat(advice.transmittedAt()).isEqualTo(clock.instant());
    assertThat(advice.originalStan()).isEqualTo(row.get("issuer_stan"));
    assertThat(advice.originalTransmittedAt()).isEqualTo(FORWARDED_AT);
    assertThat(advice.authCode()).isEmpty();
    // Compared without the card, which has no equals, and then with it.
    assertThat(advice.original())
        .usingRecursiveComparison()
        .ignoringFields("pan")
        .isEqualTo(request);
    assertThat(
            StoredRequests.VAULT
                .reveal(advice.original().pan(), advice.original().key().panContext())
                .equals(StoredRequests.CARD))
        .as("the card is the one stored")
        .isTrue();
    assertThat(advice(id))
        .containsEntry("state", "PENDING")
        .containsEntry("attempts", "1")
        .containsEntry("next_attempt_at", "2026-12-24 10:00:40+00");
  }

  @Test
  void claimedAdvice_isDueAgain_afterItsLeaseOnly() {
    timedOut("BANK_A");
    Advice first = claimed("BANK_A");

    clock.advance(LEASE.minusMillis(1));
    assertThat(saf.claim("BANK_A")).isEqualTo(new NothingDue());
    clock.advance(Duration.ofMillis(1));
    Advice second = claimed("BANK_A");

    assertThat(second.id()).isEqualTo(first.id());
    assertThat(second.earlierAttempts()).isEqualTo(1);
    assertThat(second.stan()).isEqualTo(first.stan());
    assertThat(second.transmittedAt()).isEqualTo(first.transmittedAt());
  }

  @Test
  void adviceOfAnotherIssuer_orDone_orNotDue_isNotClaimed() {
    timedOut("BANK_B");
    assertThat(saf.claim("BANK_A")).as("another issuer").isEqualTo(new NothingDue());

    Advice own = claimed("BANK_B");
    assertThat(saf.finish(own, ResponseCode.APPROVED)).isEqualTo(new ChangeResult.Changed());
    clock.advance(LEASE);
    assertThat(saf.claim("BANK_B")).as("done").isEqualTo(new NothingDue());

    TestClock early = new TestClock(FORWARDED_AT.plusSeconds(1));
    Journal atOnce = new Journal(database, early, ANSWER_TIMEOUT);
    long id =
        ((Inserted) atOnce.insertForwarded(StoredRequests.next(), "BANK_A", FORWARDED_AT)).id();
    assertThat(atOnce.timeOut(id, ReversalReason.LINK_LOST)).isEqualTo(new ChangeResult.Changed());
    SafStore earlySaf = new SafStore(database, atOnce, early, LEASE);
    early.advance(Duration.ofSeconds(9).minusMillis(1));
    assertThat(earlySaf.claim("BANK_A")).as("not due").isEqualTo(new NothingDue());
    early.advance(Duration.ofMillis(1));
    assertThat(earlySaf.claim("BANK_A")).as("due").isInstanceOf(Claimed.class);
  }

  @Test
  void theOneDueForLongest_isClaimedFirst() throws Exception {
    long first = timedOut("BANK_A");
    long second = timedOut("BANK_A");
    server.run(
        "UPDATE saf SET next_attempt_at = next_attempt_at - interval '1 s' WHERE journal_id = "
            + second);

    assertThat(claimed("BANK_A").journalId()).isEqualTo(second);
    assertThat(claimed("BANK_A").journalId()).isEqualTo(first);
  }

  /** The holder's lock is that of a claim that has not committed yet. */
  @Test
  void twoClaimsAtOnce_getDifferentRows_withoutWaiting() throws Exception {
    long first = timedOut("BANK_A");
    long second = timedOut("BANK_A");
    try (Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      TestDatabase.run(
          holder, "UPDATE saf SET attempts = attempts + 1 WHERE journal_id = " + first);

      assertThat(claimed("BANK_A").journalId()).isEqualTo(second);
      assertThat(saf.claim("BANK_A")).isEqualTo(new NothingDue());

      holder.rollback();
    }
  }

  @Test
  void finish_reversesTheAuthorization_andKeepsItsCode() {
    long id = timedOut("BANK_A");
    Advice advice = claimed("BANK_A");
    clock.advance(Duration.ofSeconds(1));

    assertThat(saf.finish(advice, ResponseCode.DUPLICATE)).isEqualTo(new ChangeResult.Changed());

    assertThat(advice(id))
        .containsEntry("state", "DONE")
        .containsEntry("response_code", "94")
        .containsEntry("updated_at", "2026-12-24 10:00:11+00");
    assertThat(journalRow(id))
        .containsEntry("state", "REVERSED")
        .containsEntry("response_code", "68")
        .containsEntry("updated_at", "2026-12-24 10:00:11+00");
    assertThat(events(id))
        .last()
        .isEqualTo(
            Map.of(
                "event", "state_changed",
                "from_state", "TIMED_OUT",
                "to_state", "REVERSED",
                "detail", "advice confirmed with 94"));
  }

  /** As an acquirer's reversal will leave it: the approval is sent back with its code. */
  @Test
  void adviceForAnApproval_carriesItsAuthorizationCode_andTheRowKeepsIt() throws Exception {
    long id = timedOut("BANK_A");
    server.run(
        "UPDATE journal SET state = 'REVERSING', response_code = '00', auth_code = 'A1B2C3'"
            + " WHERE id = "
            + id);

    Advice advice = claimed("BANK_A");
    assertThat(advice.authCode()).contains("A1B2C3");
    assertThat(saf.finish(advice, ResponseCode.APPROVED)).isEqualTo(new ChangeResult.Changed());

    assertThat(journalRow(id))
        .containsEntry("state", "REVERSED")
        .containsEntry("response_code", "00")
        .containsEntry("auth_code", "A1B2C3");
  }

  /** Both have found the advice as PENDING and wait for its lock, then go on. */
  @Test
  void twoFinishesAtOnce_changeOneRow() throws Exception {
    long id = timedOut("BANK_A");
    Advice advice = claimed("BANK_A");
    try (Connection holder = server.connect();
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "SELECT id FROM saf WHERE journal_id = " + id + " FOR UPDATE");
      Future<ChangeResult> one = threads.submit(() -> saf.finish(advice, ResponseCode.APPROVED));
      Future<ChangeResult> two = threads.submit(() -> saf.finish(advice, ResponseCode.APPROVED));
      try {
        Await.until("both to wait for the lock", () -> server.waitingForALock() == 2);
      } finally {
        holder.rollback();
      }

      assertThat(List.of(one.get(20, TimeUnit.SECONDS), two.get(20, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(new ChangeResult.Changed(), new ChangeResult.LostRace());
    }
    assertThat(events(id))
        .extracting(event -> event.get("event") + " " + event.get("to_state"))
        .startsWith("received FORWARDED", "state_changed TIMED_OUT")
        .hasSize(4)
        .contains("state_changed REVERSED", "lost_race null");
  }

  /** The advice is set by hand: only {@code finish} ends one, and it changes the journal too. */
  @Test
  void finishOfAnAdviceThatIsDone_changesNothing() throws Exception {
    long id = timedOut("BANK_A");
    Advice advice = claimed("BANK_A");
    server.run("UPDATE saf SET state = 'DONE', response_code = '94' WHERE journal_id = " + id);
    Map<String, String> before = advice(id);
    clock.advance(Duration.ofSeconds(1));

    assertThat(saf.finish(advice, ResponseCode.APPROVED)).isEqualTo(new ChangeResult.LostRace());

    assertThat(advice(id)).isEqualTo(before);
    assertThat(journalRow(id)).containsEntry("state", "TIMED_OUT");
  }

  /** The other change has the journal row and commits while the finish waits for it. */
  @Test
  void finishThatLosesTheJournalRow_leavesTheAdvicePending() throws Exception {
    long id = timedOut("BANK_A");
    Advice advice = claimed("BANK_A");
    try (Connection other = server.connect();
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      other.setAutoCommit(false);
      TestDatabase.run(
          other,
          "UPDATE journal SET state = 'REVERSING', response_code = '00', auth_code = 'A1B2C3'"
              + " WHERE id = "
              + id);
      Future<ChangeResult> finish = threads.submit(() -> saf.finish(advice, ResponseCode.APPROVED));
      try {
        Await.until("the finish to wait for the lock", () -> server.waitingForALock() == 1);
      } finally {
        other.commit();
      }

      assertThat(finish.get(20, TimeUnit.SECONDS)).isEqualTo(new ChangeResult.LostRace());
    }
    assertThat(advice(id)).containsEntry("state", "PENDING").containsEntry("response_code", null);
    assertThat(journalRow(id)).containsEntry("state", "REVERSING");
    assertThat(events(id))
        .last()
        .satisfies(event ->
            assertThat(event)
                .containsEntry("event", "lost_race")
                .containsEntry("detail", "wanted TIMED_OUT to REVERSED"));
  }

  @Test
  void finishThatFails_leavesTheAdvicePending() throws Exception {
    long id = timedOut("BANK_A");
    Advice advice = claimed("BANK_A");
    server.run(
        "CREATE TRIGGER refuse BEFORE UPDATE ON journal FOR EACH ROW EXECUTE FUNCTION refuse()");
    try (Logs logs = Logs.of(SafStore.class)) {
      assertThat(saf.finish(advice, ResponseCode.APPROVED)).isEqualTo(new ChangeResult.Failed());

      assertThat(logs.all())
          .containsExactly(
              "event=journal_failed step=finish_advice saf="
                  + advice.id()
                  + " id="
                  + id
                  + " stan="
                  + advice.stan()
                  + " attempt=1 sqlstate=P0001 error=PSQLException");
    }

    assertThat(advice(id)).containsEntry("state", "PENDING").containsEntry("response_code", null);
    assertThat(journalRow(id)).containsEntry("state", "TIMED_OUT");
  }

  @Test
  void refusal_isInTheHistory_andTheAdviceStays() {
    long id = timedOut("BANK_A");
    Advice advice = claimed("BANK_A");

    saf.noteRefusal(advice, ResponseCode.FORMAT_ERROR);

    assertThat(events(id))
        .last()
        .satisfies(event ->
            assertThat(event)
                .containsEntry("event", "advice_refused")
                .containsEntry("detail", "with 30")
                .containsEntry("to_state", null));
    assertThat(advice(id)).containsEntry("state", "PENDING");
    assertThat(journalRow(id)).containsEntry("state", "TIMED_OUT");
  }

  @Test
  void claimWithoutAConnection_fails() throws Exception {
    timedOut("BANK_A");
    DatabaseConfig config =
        server.config().poolSize(1).connectionWait(Duration.ofMillis(250)).build();
    try (Database small = Database.open(config);
        Connection taken = small.connection();
        Logs logs = Logs.of(SafStore.class)) {
      assertThat(taken.isValid(1)).isTrue();

      assertThat(new SafStore(small, journal, clock, LEASE).claim("BANK_A"))
          .isEqualTo(new ClaimResult.Failed());

      assertThat(logs.all())
          .containsExactly(
              "event=journal_failed step=claim issuer=BANK_A sqlstate=none"
                  + " error=SQLTransientConnectionException");
    }
  }

  /** With enough finished rows that reading the whole table would be the dearer plan. */
  @Test
  void claim_usesTheIndexOfDueRows() throws Exception {
    long template = timedOut("BANK_A");
    try (Connection connection = server.connect()) {
      connection.setAutoCommit(false);
      TestDatabase.run(
          connection,
          """
          WITH copies AS (
            INSERT INTO journal (acquirer_id, stan, transmitted_at, state, pan_masked,
              pan_ciphertext, pan_hash, pan_key_version, processing_code, amount, currency,
              local_time, local_date, rrn, terminal_id, merchant_id, issuer_id, issuer_stan,
              issuer_transmitted_at, response_code, received_at, updated_at)
            SELECT acquirer_id, lpad(n::text, 6, '0'), transmitted_at - interval '1 day',
              'REVERSED', pan_masked, pan_ciphertext, pan_hash, pan_key_version, processing_code,
              amount, currency, local_time, local_date, rrn, terminal_id, merchant_id, issuer_id,
              lpad(n::text, 6, '0'), issuer_transmitted_at - interval '1 day', '68', received_at,
              updated_at
            FROM journal, generate_series(1, 5000) n WHERE id = %d
            RETURNING id)
          INSERT INTO saf (journal_id, issuer_id, state, reason, stan, transmitted_at, attempts,
            next_attempt_at, response_code, created_at, updated_at)
          SELECT id, 'BANK_A', 'DONE', 'timeout', '000001', now(), 1, now(), '00', now(), now()
          FROM copies
          """
              .formatted(template));
      TestDatabase.run(connection, "ANALYZE saf");
      StringBuilder plan = new StringBuilder();
      try (PreparedStatement explain = connection.prepareStatement("EXPLAIN " + SafStore.CLAIM)) {
        explain.setString(1, "BANK_A");
        for (int i = 2; i <= 4; i++) {
          explain.setObject(i, Journal.utc(clock.instant()));
        }
        try (ResultSet lines = explain.executeQuery()) {
          while (lines.next()) {
            plan.append(lines.getString(1)).append('\n');
          }
        }
      }
      connection.rollback();

      assertThat(plan.toString()).contains("saf_due").doesNotContain("Seq Scan on saf");
    }
  }
}
