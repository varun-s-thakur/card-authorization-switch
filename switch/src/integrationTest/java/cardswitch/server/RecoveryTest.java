package cardswitch.server;

import static cardswitch.server.Authorizations.answerTo;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.Wire;
import cardswitch.server.card.PanKeys;
import cardswitch.server.card.TestKeys;
import cardswitch.server.journal.Database;
import cardswitch.server.journal.InsertResult.Inserted;
import cardswitch.server.journal.Journal;
import cardswitch.server.journal.StoredRequests;
import cardswitch.server.journal.TestDatabase;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Section 34 of docs/design.md: every row comes to its end, after a stop and after an update that
 * failed. The whole switch with a real database and an issuer that does what the test says. The
 * clock stands still, so a row is old only when a test says so.
 */
@Timeout(60)
class RecoveryTest {

  private static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");
  private static final Duration AGE = Duration.ofSeconds(60);
  private static final Duration OLD = AGE.plusSeconds(1);

  /** Longer than any test runs: a wait that ends was ended by something else. */
  private static final Duration LONG = Duration.ofMinutes(5);

  /** How long a test looks for a message that must not come. A correct switch can't fail it. */
  private static final Duration QUIET = Duration.ofMillis(200);

  private static final JournalSweep.Limits OFTEN =
      new JournalSweep.Limits(Duration.ofMillis(5), AGE, 100);

  private final TestClock clock = new TestClock(NOW);
  // The same at every start of a test: what one stored, the next has to read.
  private final PanKeys keys = PanKeys.fromEnvironment(TestKeys.environment(1));
  private final Logs logs = Logs.of(JournalSweep.class);
  private TestDatabase database;
  private ScriptedIssuer issuer;
  private SwitchServer server;
  private Peer atIssuer;
  private Peer acquirer;

  @BeforeEach
  void prepare() throws Exception {
    database = TestDatabase.create();
    issuer = new ScriptedIssuer();
    // It makes the tables.
    Database.open(database.config().build()).close();
    IssuerAddress address = issuer.address("BANK_A");
    database.run(
        "INSERT INTO issuer VALUES ('BANK_A', '%s', %d)".formatted(address.host(), address.port()));
    database.run(
        "INSERT INTO route (bin_low, bin_high, issuer_id) VALUES (99999900, 99999999, 'BANK_A')");
    database.run(
        "CREATE FUNCTION refuse() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$");
    database.run(
        "CREATE FUNCTION pause() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN PERFORM pg_advisory_xact_lock(15); RETURN NULL; END $$");
  }

  /** Starts the switch and waits until its link is up. */
  private void start() throws Exception {
    try (Logs link = Logs.of(IssuerLink.class)) {
      server =
          SwitchServer.open(
              SwitchConfig.builder()
                  .port(0)
                  .metricsPort(0)
                  .drainTimeout(Duration.ofMillis(300))
                  .sweepLimits(OFTEN)
                  .build(),
              // Long limits: two tests hold a lock until both sides have done their part.
              database
                  .config()
                  .lockTimeout(Duration.ofSeconds(30))
                  .statementTimeout(Duration.ofSeconds(40))
                  .socketTimeout(Duration.ofSeconds(50))
                  .build(),
              keys,
              TestLinks.quick()
                  .answerTimeout(Duration.ofSeconds(29))
                  .adviceIdlePause(Duration.ofMillis(5))
                  .build(),
              clock);
      atIssuer = issuer.acceptUp();
      Await.until("the link", () -> !link.lines(Level.INFO, "event=issuer_up ").isEmpty());
    }
    acquirer = Peer.connect(server.port());
  }

  private void stop() throws Exception {
    acquirer.close();
    server.close();
    assertThat(server.isTerminated()).as("no thread is left").isTrue();
    atIssuer.close();
  }

  @AfterEach
  void endEverything() throws Exception {
    logs.close();
    if (server != null) {
      stop();
    }
    issuer.close();
  }

  private String stateOf(int stan) {
    return row(stan).get("state");
  }

  private Map<String, String> row(int stan) {
    return database
        .rows("SELECT * FROM journal WHERE stan = '" + Authorizations.stan(stan) + "'")
        .getFirst();
  }

  private List<Map<String, String>> advices(int stan) {
    return database.rows("SELECT * FROM saf WHERE journal_id = " + row(stan).get("id"));
  }

  private void awaitState(int stan, String state) {
    Await.until(stan + " to be " + state, () -> stateOf(stan).equals(state));
  }

  private String originalIn(IsoMessage advice) {
    return advice.get(Field.ORIGINAL_DATA_ELEMENTS).orElseThrow().substring(4, 10);
  }

  @Test
  void stopWithRequestsInFlight_everyOneIsReversedOnce_afterTheNextStart() throws Exception {
    int count = 3;
    start();
    for (int stan = 1; stan <= count; stan++) {
      acquirer.send(Authorizations.request(stan));
    }
    List<String> sent = atIssuer.receiveStans(count);
    stop();
    for (int stan = 1; stan <= count; stan++) {
      assertThat(stateOf(stan)).as("premise").isEqualTo("FORWARDED");
    }
    clock.advance(OLD);

    start();

    List<String> undone = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      IsoMessage advice = atIssuer.receive().orElseThrow();
      assertThat(advice.mti()).isEqualTo(Mti.REVERSAL_ADVICE);
      undone.add(originalIn(advice));
      atIssuer.send(answerTo(advice));
    }
    assertThat(undone).containsExactlyInAnyOrderElementsOf(sent);
    for (int stan = 1; stan <= count; stan++) {
      awaitState(stan, "REVERSED");
      assertThat(advices(stan))
          .singleElement()
          .satisfies(advice ->
              assertThat(advice)
                  .containsEntry("state", "DONE")
                  .containsEntry("reason", "recovered")
                  .containsEntry("attempts", "1"));
    }
    atIssuer.assertNothingArrivesFor(QUIET);
  }

  /** The issuer has approved, and nobody was told. No restart is needed to undo it. */
  @Test
  void updateThatFailsWhileTheSwitchRuns_isFinishedWithoutARestart() throws Exception {
    start();
    acquirer.send(Authorizations.request(1));
    IsoMessage sent = atIssuer.receive().orElseThrow();
    database.run(
        "CREATE TRIGGER test BEFORE UPDATE ON journal FOR EACH ROW EXECUTE FUNCTION refuse()");
    try (Logs journal = Logs.of(Journal.class)) {
      atIssuer.send(answerTo(sent));
      Await.until("the failure", () -> !journal.all().isEmpty());
    }
    database.run("DROP TRIGGER test ON journal");
    assertThat(stateOf(1)).as("premise").isEqualTo("FORWARDED");
    clock.advance(OLD);

    IsoMessage advice = atIssuer.receive().orElseThrow();
    atIssuer.send(answerTo(advice));

    awaitState(1, "REVERSED");
    assertThat(originalIn(advice)).isEqualTo(sent.get(Field.STAN).orElseThrow());
    assertThat(logs.all()).containsExactly("event=recovered count=1");
    acquirer.assertNothingArrivesFor(QUIET);
  }

  /** The second row shows that the sweep has looked while the first was there. */
  @Test
  void youngRow_isLeftAlone_whileAnOldOneIsFinished() throws Exception {
    start();
    acquirer.send(Authorizations.request(1));
    assertThat(atIssuer.receive()).isPresent();
    clock.advance(Duration.ofSeconds(31));
    acquirer.send(Authorizations.request(2));
    IsoMessage young = atIssuer.receive().orElseThrow();
    clock.advance(Duration.ofSeconds(30));

    awaitState(1, "TIMED_OUT");

    assertThat(stateOf(2)).isEqualTo("FORWARDED");
    assertThat(atIssuer.receive().orElseThrow().mti()).isEqualTo(Mti.REVERSAL_ADVICE);
    atIssuer.send(answerTo(young));
    assertThat(acquirer.receiveStans(1)).containsExactly("000002");
    assertThat(stateOf(2)).isEqualTo("APPROVED");
  }

  /** The sweep has written the row but not committed it, and the answer waits for it. */
  @Test
  void sweepAndTheAnswerAtOnce_sweepFirst_theAnswerSendsNothing() throws Exception {
    start();
    acquirer.send(Authorizations.request(1));
    IsoMessage sent = atIssuer.receive().orElseThrow();
    pauseAfterAChangeTo("TIMED_OUT");
    try (Connection holder = database.connect()) {
      hold(holder);
      clock.advance(OLD);
      Await.until("the sweep to wait", () -> database.waitingForALock() == 1);
      atIssuer.send(answerTo(sent));
      Await.until("the answer to wait", () -> database.waitingForALock() == 2);
      holder.rollback();
    }

    assertThat(atIssuer.receive().orElseThrow().mti()).isEqualTo(Mti.REVERSAL_ADVICE);
    acquirer.assertNothingArrivesFor(QUIET);
    assertThat(stateOf(1)).isEqualTo("TIMED_OUT");
    assertThat(advices(1)).hasSize(1);
  }

  /** The approval is written but not committed. The sweep passes it by and finishes the other. */
  @Test
  void sweepAndTheAnswerAtOnce_answerFirst_theApprovalStays() throws Exception {
    start();
    acquirer.send(Authorizations.request(1), Authorizations.request(2));
    List<IsoMessage> sent =
        List.of(atIssuer.receive().orElseThrow(), atIssuer.receive().orElseThrow());
    String numberOfTheFirst = row(1).get("issuer_stan");
    IsoMessage first =
        sent.stream()
            .filter(message -> message.get(Field.STAN).orElseThrow().equals(numberOfTheFirst))
            .findFirst()
            .orElseThrow();
    pauseAfterAChangeTo("APPROVED");
    try (Connection holder = database.connect()) {
      hold(holder);
      atIssuer.send(answerTo(first));
      Await.until("the answer to wait", () -> database.waitingForALock() == 1);
      clock.advance(OLD);
      awaitState(2, "TIMED_OUT");
      assertThat(stateOf(1)).isEqualTo("FORWARDED");
      holder.rollback();
    }

    IsoMessage answer = acquirer.receive().orElseThrow();
    assertThat(answer.get(Field.STAN)).contains("000001");
    assertThat(answer.responseCode()).contains(ResponseCode.APPROVED);
    assertThat(stateOf(1)).isEqualTo("APPROVED");
    assertThat(advices(1)).isEmpty();
  }

  /** The close of the pool ends the statement. */
  @Test
  void sweepInAStatementAtTheStop_isLeftToThePool_andEnds() throws Exception {
    start();
    acquirer.send(Authorizations.request(1));
    assertThat(atIssuer.receive()).isPresent();
    pauseAfterAChangeTo("TIMED_OUT");
    try (Connection holder = database.connect()) {
      hold(holder);
      clock.advance(OLD);
      Await.until("the sweep to wait", () -> database.waitingForALock() == 1);

      server.close();

      assertThat(logs.all()).containsExactly("event=sweep_still_running");
      Await.until("the sweep to end", server::isTerminated);
      assertThat(stateOf(1)).isEqualTo("FORWARDED");
    }
  }

  private void pauseAfterAChangeTo(String state) throws Exception {
    database.run(
        "CREATE TRIGGER test AFTER UPDATE ON journal FOR EACH ROW WHEN (NEW.state = '"
            + state
            + "' AND OLD.state = 'FORWARDED') EXECUTE FUNCTION pause()");
  }

  private static void hold(Connection holder) throws Exception {
    holder.setAutoCommit(false);
    TestDatabase.run(holder, "SELECT pg_advisory_xact_lock(15)");
  }

  /** The approval, its 0400 and the advice that follows, with the issuer's own numbers. */
  @Test
  void reversalOfAnApproval_reachesTheIssuer_withTheAuthorizationCode() throws Exception {
    start();
    acquirer.send(Authorizations.request(1));
    IsoMessage sent = atIssuer.receive().orElseThrow();
    atIssuer.send(answerTo(sent));
    assertThat(acquirer.receive()).isPresent();
    // The sample names 000001 of the same time and acquirer in its field 90.
    SortedMap<Integer, String> fields = Wire.fields(Authorizations.request(77));
    fields.put(90, "0100" + "000001" + fields.get(7) + "00000123456" + "0".repeat(11));

    acquirer.send(Authorizations.decode(Mti.REVERSAL_REQUEST, fields));

    IsoMessage answer = acquirer.receive().orElseThrow();
    assertThat(answer.mti()).isEqualTo(Mti.REVERSAL_RESPONSE);
    assertThat(answer.responseCode()).contains(ResponseCode.APPROVED);
    IsoMessage advice = atIssuer.receive().orElseThrow();
    assertThat(advice.mti()).isEqualTo(Mti.REVERSAL_ADVICE);
    assertThat(originalIn(advice)).isEqualTo(sent.get(Field.STAN).orElseThrow());
    assertThat(advice.get(Field.AUTHORIZATION_CODE))
        .isEqualTo(answerTo(sent).get(Field.AUTHORIZATION_CODE));
    atIssuer.send(answerTo(advice));
    awaitState(1, "REVERSED");
    assertThat(row(1)).containsEntry("response_code", "00");
  }

  /** The pause is longer than the test, so all of it is the first look. */
  @Test
  void moreRowsThanOneStatementMayChange_areFinishedWithoutAPause() throws Exception {
    try (Database open = Database.open(database.config().build())) {
      Journal journal = new Journal(open, clock, Duration.ofSeconds(10));
      database.run("INSERT INTO issuer VALUES ('BANK_B', '127.0.0.1', 1)");
      for (int i = 0; i < 250; i++) {
        assertThat(journal.insertForwarded(StoredRequests.next(), "BANK_B", NOW))
            .isInstanceOf(Inserted.class);
      }
      clock.advance(OLD);

      JournalSweep sweep = JournalSweep.start(journal, new JournalSweep.Limits(LONG, AGE, 100));
      try {
        Await.until("three looks", () -> logs.all().size() == 3);
      } finally {
        sweep.close();
      }
      assertThat(sweep.isTerminated()).isTrue();
    }

    assertThat(logs.all())
        .containsExactly(
            "event=recovered count=100", "event=recovered count=100", "event=recovered count=50");
    assertThat(database.rows("SELECT id FROM journal WHERE state = 'TIMED_OUT'")).hasSize(250);
    assertThat(database.rows("SELECT id FROM saf")).hasSize(250);
  }

  /** Nobody starts the thread again, so neither may end it. */
  @Test
  void lookThatFails_isRepeated_afterAFaultToo() throws Exception {
    try (Database open = Database.open(database.config().build())) {
      AtomicBoolean faulty = new AtomicBoolean(true);
      TestClock moving = new TestClock(NOW);
      Journal journal = new Journal(open, new FaultyClock(moving, faulty), Duration.ofSeconds(10));
      try (Logs statements = Logs.of(Journal.class);
          JournalSweep sweep = JournalSweep.start(journal, OFTEN)) {
        Await.until("the fault", () -> logs.all().size() >= 2);
        database.run("ALTER TABLE saf RENAME TO hidden");
        faulty.set(false);
        Await.until("the failures", () -> statements.all().size() >= 2);
        assertThat(statements.all())
            .allMatch(line -> line.startsWith("event=journal_failed step=sweep "));
        database.run("ALTER TABLE hidden RENAME TO saf");
        assertThat(journal.insertForwarded(StoredRequests.next(), "BANK_A", NOW))
            .isInstanceOf(Inserted.class);
        moving.advance(OLD);

        Await.until("the row", () -> logs.all().contains("event=recovered count=1"));
        assertThat(sweep.isTerminated()).isFalse();
      }
    }
    assertThat(logs.lines(Level.SEVERE, "event="))
        .isNotEmpty()
        .allMatch(line ->
            line.equals("event=bug thread=journal-sweep error=java.lang.IllegalStateException"));
  }

  /** Throws until it is told not to. */
  private static final class FaultyClock extends Clock {

    private final Clock clock;
    private final AtomicBoolean faulty;

    FaultyClock(Clock clock, AtomicBoolean faulty) {
      this.clock = clock;
      this.faulty = faulty;
    }

    @Override
    public Instant instant() {
      if (faulty.get()) {
        throw new IllegalStateException("a fault of the test");
      }
      return clock.instant();
    }

    @Override
    public ZoneId getZone() {
      return clock.getZone();
    }

    @Override
    public Clock withZone(ZoneId zone) {
      throw new UnsupportedOperationException("the switch uses UTC only");
    }
  }
}
