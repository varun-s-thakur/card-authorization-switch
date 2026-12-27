package cardswitch.server.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The queue of docs/design.md section 31, against a real PostgreSQL. */
@Timeout(60)
class SafStoreTest {

  private static final Instant FORWARDED_AT = Instant.parse("2026-12-24T10:00:00Z");
  private static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration LEASE = Duration.ofSeconds(30);
  private static final int MOST_REFUSALS = 10;
  private static final SafStore.Limits LIMITS =
      new SafStore.Limits(LEASE, Duration.ofMinutes(30), MOST_REFUSALS);

  private static TestDatabase server;
  private static Database database;

  private final TestClock clock = new TestClock(FORWARDED_AT.plus(ANSWER_TIMEOUT));
  private final Journal journal = new Journal(database, clock, ANSWER_TIMEOUT);
  private final SafStore saf = new SafStore(database, journal, clock, LIMITS, () -> 0);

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
    server.run("DROP TRIGGER IF EXISTS refuse ON journal_event");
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
    SafStore earlySaf = new SafStore(database, atOnce, early, LIMITS, () -> 0);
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

  /** The pauses of the design, with the smallest and the largest random part. */
  @ParameterizedTest
  @CsvSource({
    "0, 30, 37.5",
    "1, 60, 75",
    "2, 120, 150",
    "3, 240, 300",
    "4, 480, 600",
    "5, 960, 1200",
    "6, 1800, 2250",
    "7, 1800, 2250",
    "9, 1800, 2250",
    "2000000000, 1800, 2250"
  })
  void pauseAfterAnAttempt_doublesUpToTheLongest(int earlier, double shortest, double longest)
      throws Exception {
    long id = timedOut("BANK_A");
    for (double random : new double[] {0, Math.nextDown(1.0)}) {
      server.run(
          "UPDATE saf SET attempts = %d, next_attempt_at = '2026-12-24 10:00:10Z'"
              .formatted(earlier));

      assertThat(new SafStore(database, journal, clock, LIMITS, () -> random).claim("BANK_A"))
          .isInstanceOf(Claimed.class);

      String pause =
          server
              .rows(
                  "SELECT extract(epoch FROM next_attempt_at - updated_at) AS pause FROM saf"
                      + " WHERE journal_id = "
                      + id)
              .getFirst()
              .get("pause");
      assertThat(Double.parseDouble(pause)).isEqualTo(random == 0 ? shortest : longest);
    }
  }

  /** For tests that want even pauses. */
  @Test
  void longestPauseOfOneLease_keepsThePausesEven() {
    timedOut("BANK_A");
    SafStore even =
        new SafStore(database, journal, clock, new SafStore.Limits(LEASE, LEASE, 1), () -> 0);
    for (int attempt = 0; attempt < 4; attempt++) {
      assertThat(even.claim("BANK_A")).isInstanceOf(Claimed.class);
      clock.advance(LEASE.minusMillis(1));
      assertThat(even.claim("BANK_A")).isEqualTo(new NothingDue());
      clock.advance(Duration.ofMillis(1));
    }
  }

  @Test
  void limitsThatMakeNoSense_areRefused() {
    assertThatThrownBy(() -> new SafStore.Limits(LEASE, LEASE.minusMillis(1), 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SafStore.Limits(LEASE, LEASE, 0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void tenthRefusal_makesADeadLetter_andTheNinthDoesNot() {
    long id = timedOut("BANK_A");
    Map<String, String> authorization = journalRow(id);
    for (int refusal = 1; refusal < MOST_REFUSALS; refusal++) {
      assertThat(saf.refuse(claimed("BANK_A"), ResponseCode.FORMAT_ERROR))
          .isEqualTo(new RefusalResult.Counted());
      assertThat(advice(id))
          .containsEntry("state", "PENDING")
          .containsEntry("refusals", Integer.toString(refusal))
          .containsEntry("response_code", null);
      assertThat(events(id))
          .last()
          .satisfies(event ->
              assertThat(event)
                  .containsEntry("event", "advice_refused")
                  .containsEntry("to_state", null));
      clock.advance(Duration.ofMinutes(30));
    }

    assertThat(saf.refuse(claimed("BANK_A"), ResponseCode.INVALID_TRANSACTION))
        .isEqualTo(new RefusalResult.DeadLetter(MOST_REFUSALS));

    assertThat(advice(id))
        .containsEntry("state", "DEAD_LETTER")
        .containsEntry("attempts", "10")
        .containsEntry("refusals", "10")
        .containsEntry("response_code", "12");
    assertThat(events(id))
        .last()
        .satisfies(event ->
            assertThat(event)
                .containsEntry("event", "dead_letter")
                .containsEntry("detail", "refusal 10 with 12"));
    assertThat(journalRow(id)).as("the authorization").isEqualTo(authorization);
    clock.advance(Duration.ofDays(1));
    assertThat(saf.claim("BANK_A")).as("a dead letter is not claimed").isEqualTo(new NothingDue());
  }

  /** Attempts without an answer never lead to a dead letter, however many there were. */
  @Test
  void refusalAfterManyAttempts_isTheFirst() throws Exception {
    long id = timedOut("BANK_A");
    server.run("UPDATE saf SET attempts = 5000 WHERE journal_id = " + id);

    assertThat(saf.refuse(claimed("BANK_A"), ResponseCode.FORMAT_ERROR))
        .isEqualTo(new RefusalResult.Counted());

    assertThat(advice(id)).containsEntry("state", "PENDING").containsEntry("refusals", "1");
  }

  /** Only the number of the attempt can stop this one: the advice is still PENDING. */
  @Test
  void refusalOfAnEarlierAttempt_countsNothing() {
    long id = timedOut("BANK_A");
    Advice first = claimed("BANK_A");
    clock.advance(LEASE);
    Advice second = claimed("BANK_A");
    assertThat(second.id()).as("premise").isEqualTo(first.id());
    Map<String, String> before = advice(id);
    clock.advance(Duration.ofSeconds(1));

    assertThat(saf.refuse(first, ResponseCode.FORMAT_ERROR))
        .isEqualTo(new RefusalResult.LostRace());

    assertThat(advice(id)).isEqualTo(before);
    assertThat(events(id))
        .last()
        .satisfies(event ->
            assertThat(event)
                .containsEntry("event", "lost_race")
                .containsEntry("detail", "wanted to count the refusal of attempt 1"));
    assertThat(saf.refuse(second, ResponseCode.FORMAT_ERROR))
        .isEqualTo(new RefusalResult.Counted());
  }

  /** Only the state can stop this one: it is still the same attempt. */
  @Test
  void refusalOfAnAdviceThatIsDone_changesNothing() throws Exception {
    long id = timedOut("BANK_A");
    Advice advice = claimed("BANK_A");
    server.run("UPDATE saf SET state = 'DONE', response_code = '94' WHERE journal_id = " + id);
    Map<String, String> before = advice(id);
    clock.advance(Duration.ofSeconds(1));

    assertThat(saf.refuse(advice, ResponseCode.FORMAT_ERROR))
        .isEqualTo(new RefusalResult.LostRace());

    assertThat(advice(id)).isEqualTo(before);
  }

  /** In the other order it and a {@code finish} could each wait for the row of the other. */
  @Test
  void refusal_waitsForTheJournalRow_beforeItLocksTheAdvice() throws Exception {
    long id = timedOut("BANK_A");
    Advice advice = claimed("BANK_A");
    try (Connection holder = server.connect();
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "SELECT id FROM journal WHERE id = " + id + " FOR UPDATE");
      Future<RefusalResult> refusal =
          threads.submit(() -> saf.refuse(advice, ResponseCode.FORMAT_ERROR));
      try {
        Await.until("the refusal to wait for the lock", () -> server.waitingForALock() == 1);
        // Fails at once if the refusal has the advice.
        TestDatabase.run(
            holder, "SELECT id FROM saf WHERE journal_id = " + id + " FOR UPDATE NOWAIT");
      } finally {
        holder.rollback();
      }

      assertThat(refusal.get(20, TimeUnit.SECONDS)).isEqualTo(new RefusalResult.Counted());
    }
  }

  @Test
  void refusalThatFails_countsNothing() throws Exception {
    long id = timedOut("BANK_A");
    Advice advice = claimed("BANK_A");
    Map<String, String> before = advice(id);
    server.run(
        "CREATE TRIGGER refuse BEFORE INSERT ON journal_event"
            + " FOR EACH ROW EXECUTE FUNCTION refuse()");
    try (Logs logs = Logs.of(SafStore.class)) {
      assertThat(saf.refuse(advice, ResponseCode.FORMAT_ERROR))
          .isEqualTo(new RefusalResult.Failed());

      assertThat(logs.all())
          .containsExactly(
              "event=journal_failed step=refuse_advice saf="
                  + advice.id()
                  + " id="
                  + id
                  + " stan="
                  + advice.stan()
                  + " attempt=1 sqlstate=P0001 error=PSQLException");
    }
    assertThat(advice(id)).isEqualTo(before);
  }

  /** One line when it starts and one when it is over; the workers ask every second or two. */
  @Test
  void claimsThatFailInARow_areOneError_untilOneWorks() throws Exception {
    DatabaseConfig config =
        server.config().poolSize(1).connectionWait(Duration.ofMillis(250)).build();
    try (Database small = Database.open(config);
        Logs logs = Logs.ofEveryLevel(SafStore.class)) {
      SafStore store = new SafStore(small, journal, clock, LIMITS, () -> 0);
      String failure = " sqlstate=none error=SQLTransientConnectionException";
      try (Connection taken = small.connection()) {
        assertThat(taken.isValid(1)).isTrue();
        for (String issuer : List.of("BANK_A", "BANK_B", "BANK_A")) {
          assertThat(store.claim(issuer)).isEqualTo(new ClaimResult.Failed());
        }
      }
      assertThat(logs.lines(Level.SEVERE, ""))
          .containsExactly("event=journal_failed step=claim issuer=BANK_A" + failure);
      assertThat(logs.lines(Level.FINE, ""))
          .containsExactly(
              "event=journal_failed step=claim issuer=BANK_B" + failure,
              "event=journal_failed step=claim issuer=BANK_A" + failure);

      assertThat(store.claim("BANK_A")).isEqualTo(new NothingDue());
      assertThat(store.claim("BANK_A")).isEqualTo(new NothingDue());
      assertThat(logs.lines(Level.INFO, "")).containsExactly("event=claims_work_again failed=3");

      try (Connection taken = small.connection()) {
        assertThat(taken.isValid(1)).isTrue();
        assertThat(store.claim("BANK_B")).isEqualTo(new ClaimResult.Failed());
      }
      assertThat(logs.lines(Level.SEVERE, "")).as("the next time").hasSize(2);
    }
  }

  /** A stop interrupts a worker that may be in the middle of a claim. */
  @Test
  void claimCutOffByAnInterrupt_isNoError() throws Exception {
    timedOut("BANK_A");
    try (Connection holder = server.connect();
        Logs logs = Logs.ofEveryLevel(SafStore.class)) {
      holder.setAutoCommit(false);
      try (Statement lock = holder.createStatement()) {
        lock.execute("LOCK TABLE saf IN ACCESS EXCLUSIVE MODE");
      }
      CompletableFuture<ClaimResult> result = new CompletableFuture<>();
      AtomicBoolean stillInterrupted = new AtomicBoolean();
      Thread worker =
          Thread.ofVirtual()
              .start(() -> {
                result.complete(saf.claim("BANK_A"));
                stillInterrupted.set(Thread.currentThread().isInterrupted());
              });
      Await.until("the claim to wait for the lock", () -> server.waitingForALock() == 1);
      worker.interrupt();

      assertThat(result.get(10, TimeUnit.SECONDS)).isEqualTo(new ClaimResult.Failed());
      assertThat(worker.join(Duration.ofSeconds(10))).isTrue();
      assertThat(stillInterrupted).as("the worker still has to stop").isTrue();
      assertThat(logs.lines(Level.SEVERE, "")).isEmpty();
      assertThat(logs.lines(Level.INFO, ""))
          .singleElement()
          .asString()
          .startsWith("event=journal_failed step=claim issuer=BANK_A ");
      holder.rollback();
    }
  }

  @Test
  void refusal_isInTheHistory_andTheAdviceStays() {
    long id = timedOut("BANK_A");
    Advice advice = claimed("BANK_A");

    assertThat(saf.refuse(advice, ResponseCode.FORMAT_ERROR))
        .isEqualTo(new RefusalResult.Counted());

    assertThat(events(id))
        .last()
        .satisfies(event ->
            assertThat(event)
                .containsEntry("event", "advice_refused")
                .containsEntry("detail", "refusal 1 with 30")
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

      assertThat(new SafStore(small, journal, clock, LIMITS, () -> 0).claim("BANK_A"))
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
      addFinishedRows(connection, template);
      StringBuilder plan = new StringBuilder();
      try (PreparedStatement explain = connection.prepareStatement("EXPLAIN " + SafStore.CLAIM)) {
        explain.setString(1, "BANK_A");
        for (int i = 2; i <= 4; i++) {
          explain.setObject(i, Journal.utc(clock.instant()));
        }
        for (int i = 5; i <= 7; i++) {
          explain.setDouble(i, 1);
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

  /** 5,000 finished advices, so that reading the whole table would be the dearer plan. */
  private static void addFinishedRows(Connection connection, long template) throws Exception {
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
  }

  @Test
  void queues_countWhatIsOpenForEachIssuer_andNameTheOldestPendingAdvice() throws Exception {
    assertThat(saf.queues()).contains(Map.of());
    timedOut("BANK_A");
    timedOut("BANK_A");
    long done = timedOut("BANK_A");
    long given = timedOut("BANK_B");
    timedOut("BANK_B");
    // The oldest pending one of BANK_A is not the oldest of its rows.
    server.run("UPDATE saf SET created_at = '2026-12-24T09:00:00Z' WHERE journal_id = " + done);
    server.run("UPDATE saf SET state = 'DONE', response_code = '00' WHERE journal_id = " + done);
    server.run(
        "UPDATE saf SET state = 'DEAD_LETTER', response_code = '96', attempts = 10, refusals = 10,"
            + " created_at = '2026-12-24T09:00:00Z' WHERE journal_id = "
            + given);
    server.run(
        "UPDATE saf SET created_at = '2026-12-24T09:30:00Z' WHERE journal_id ="
            + " (SELECT min(journal_id) FROM saf WHERE state = 'PENDING' AND issuer_id = 'BANK_A')");

    Map<String, IssuerQueue> queues = saf.queues().orElseThrow();

    assertThat(queues.get("BANK_A"))
        .isEqualTo(new IssuerQueue(2, 0, Optional.of(Instant.parse("2026-12-24T09:30:00Z"))));
    // Created when the clock said so.
    assertThat(queues.get("BANK_B")).isEqualTo(new IssuerQueue(1, 1, Optional.of(clock.instant())));
  }

  @Test
  void queuesWithoutAConnection_areUnknown_andOnlyTheFirstFailureIsAWarning() throws Exception {
    DatabaseConfig config =
        server.config().poolSize(1).connectionWait(Duration.ofMillis(250)).build();
    try (Database small = Database.open(config);
        Logs logs = Logs.of(SafStore.class)) {
      SafStore store = new SafStore(small, journal, clock, LIMITS, () -> 0);
      try (Connection taken = small.connection()) {
        assertThat(taken.isValid(1)).isTrue();
        assertThat(store.queues()).isEmpty();
        assertThat(store.queues()).isEmpty();
      }

      assertThat(logs.all())
          .containsExactly(
              "event=journal_failed step=read_queue of=saf sqlstate=none"
                  + " error=SQLTransientConnectionException");
    }
  }

  /** The finished advices stay for good, and the metrics read the queue every few seconds. */
  @Test
  void queues_useTheIndexOfOpenAdvices() throws Exception {
    long template = timedOut("BANK_A");
    try (Connection connection = server.connect()) {
      connection.setAutoCommit(false);
      addFinishedRows(connection, template);
      StringBuilder plan = new StringBuilder();
      try (PreparedStatement explain = connection.prepareStatement("EXPLAIN " + SafStore.QUEUES);
          ResultSet lines = explain.executeQuery()) {
        while (lines.next()) {
          plan.append(lines.getString(1)).append('\n');
        }
      }
      connection.rollback();

      assertThat(plan.toString()).contains("saf_open").doesNotContain("Seq Scan on saf");
    }
  }
}
