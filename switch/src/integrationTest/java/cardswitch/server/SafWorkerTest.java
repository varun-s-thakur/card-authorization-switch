package cardswitch.server;

import static cardswitch.server.Authorizations.answerTo;
import static cardswitch.server.Authorizations.refusal;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Wire;
import cardswitch.server.Connection.SendResult;
import cardswitch.server.InFlight.Place;
import cardswitch.server.journal.Authorization;
import cardswitch.server.journal.ChangeResult;
import cardswitch.server.journal.Database;
import cardswitch.server.journal.InsertResult.Inserted;
import cardswitch.server.journal.Journal;
import cardswitch.server.journal.ReversalReason;
import cardswitch.server.journal.SafStore;
import cardswitch.server.journal.StoredRequests;
import cardswitch.server.journal.TestDatabase;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.logging.Level;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The worker of docs/design.md section 31, with a real database, real links and issuers that do
 * what the test says. The clock stands still, so an advice is due only when a test says so.
 */
@Timeout(60)
class SafWorkerTest {

  private static final Instant FORWARDED_AT = Instant.parse("2026-12-24T10:00:00Z");

  /** Longer than any test runs: a wait that ends was ended by something else. */
  private static final Duration LONG = Duration.ofMinutes(5);

  private static final Duration SHORT = Duration.ofMillis(200);
  private static final Duration LEASE = Duration.ofMinutes(10);

  /** Even pauses, so that one lease later an advice is always due again. */
  private static final SafStore.Limits LIMITS = new SafStore.Limits(LEASE, LEASE, 10);

  private static final Duration ISSUER_TIME = Duration.ofSeconds(10);

  /** As short as the pool allows. */
  private static final Duration SHORTEST_WAIT = Duration.ofMillis(250);

  /** How long a test looks for a message that must not come. A correct switch can't fail it. */
  private static final Duration QUIET = Duration.ofMillis(200);

  private static TestDatabase server;
  private static Database database;

  private final TestClock clock = new TestClock(FORWARDED_AT.plus(ISSUER_TIME));
  private final Journal journal = new Journal(database, clock, ISSUER_TIME);
  private final SafStore saf = new SafStore(database, journal, clock, LIMITS, () -> 0);
  private final AtomicLong connectionIds = new AtomicLong();
  private final Logs logs = Logs.of(SafWorker.class);
  private ScriptedIssuer issuerA;
  private ScriptedIssuer issuerB;
  private IssuerLinkConfig config;
  private IssuerLinks links;
  private SafWorkers workers;
  private Peer atA;
  private Peer atB;

  @BeforeAll
  static void openDatabase() throws Exception {
    server = TestDatabase.create();
    database = Database.open(server.config().build());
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

  @BeforeEach
  void startIssuers() throws IOException {
    issuerA = new ScriptedIssuer();
    issuerB = new ScriptedIssuer();
  }

  @AfterEach
  void endEverything() throws Exception {
    logs.close();
    if (workers != null) {
      workers.close();
      assertThat(workers.isTerminated()).as("no worker is left").isTrue();
    }
    if (links != null) {
      for (String issuer : List.of("BANK_A", "BANK_B")) {
        assertThat(links.get(issuer).orElseThrow().freeAdvicePlaces())
            .as("the place at " + issuer)
            .isEqualTo(1);
      }
      links.close();
    }
    for (Peer peer : new Peer[] {atA, atB}) {
      if (peer != null) {
        peer.close();
      }
    }
    issuerA.close();
    issuerB.close();
    server.run("DROP TRIGGER IF EXISTS refuse ON journal");
    server.run("DELETE FROM saf");
  }

  /** Opens both links, waits until they are up and starts the workers. */
  private void open(Duration answerTimeout) throws IOException {
    openLinks(answerTimeout);
    startWorkers();
  }

  private void openLinks(Duration answerTimeout) throws IOException {
    config =
        TestLinks.quick()
            .maxInFlight(1)
            .answerTimeout(answerTimeout)
            .adviceLease(LEASE)
            .adviceIdlePause(Duration.ofMillis(5))
            .build();
    links =
        IssuerLinks.open(
            List.of(issuerA.address("BANK_A"), issuerB.address("BANK_B")),
            config,
            clock,
            connectionIds::incrementAndGet);
    atA = issuerA.acceptUp();
    atB = issuerB.acceptUp();
    for (String issuer : List.of("BANK_A", "BANK_B")) {
      Await.until(
          "the link to " + issuer,
          () -> {
            Optional<Place> place = links.get(issuer).orElseThrow().tryAcquire();
            place.ifPresent(Place::close);
            return place.isPresent();
          });
    }
  }

  private void startWorkers() {
    workers = SafWorkers.start(List.of(worker("BANK_A"), worker("BANK_B")));
  }

  private SafWorker worker(String issuer) {
    return worker(issuer, links.get(issuer).orElseThrow()::tryAcquireAdvice);
  }

  private SafWorker worker(String issuer, Supplier<Optional<Place>> places) {
    return new SafWorker(issuer, places, saf, StoredRequests.VAULT, config);
  }

  private long timedOut(String issuer) {
    return timedOut(StoredRequests.next(), issuer);
  }

  /** An authorization without an answer, with its advice due as soon as the issuer had its time. */
  private long timedOut(Authorization request, String issuer) {
    long id = ((Inserted) journal.insertForwarded(request, issuer, FORWARDED_AT)).id();
    assertThat(journal.timeOut(id, ReversalReason.TIMEOUT)).isEqualTo(new ChangeResult.Changed());
    return id;
  }

  private static Map<String, String> advice(long id) {
    return server.rows("SELECT * FROM saf WHERE journal_id = " + id).getFirst();
  }

  private static Map<String, String> row(long id) {
    return server.rows("SELECT * FROM journal WHERE id = " + id).getFirst();
  }

  /** At the end of an advice that no issuer has refused, whatever else went wrong. */
  private static void awaitReversed(long id) {
    awaitReversed(id, 0);
  }

  private static void awaitReversed(long id, int refusals) {
    Await.until("the row to be reversed", () -> row(id).get("state").equals("REVERSED"));
    assertThat(advice(id))
        .containsEntry("state", "DONE")
        .containsEntry("refusals", Integer.toString(refusals));
  }

  private void awaitLine(String event) {
    Await.until(
        event, () -> logs.all().stream().anyMatch(line -> line.startsWith("event=" + event + " ")));
  }

  private String line(String event, long id, int attempt) {
    Map<String, String> advice = advice(id);
    return "event="
        + event
        + " issuer="
        + advice.get("issuer_id")
        + " saf="
        + advice.get("id")
        + " id="
        + id
        + " stan="
        + advice.get("stan")
        + " attempt="
        + attempt;
  }

  /** Not equal to the message: a failure must not print the card number. */
  private static void assertSameFields(IsoMessage one, IsoMessage other) {
    assertThat(Wire.fields(one).equals(Wire.fields(other))).as("the same fields").isTrue();
  }

  @Test
  void advice_carriesTheRequestAndNamesIt_andTheRowEndsAsReversed() throws Exception {
    long id = timedOut("BANK_A");
    open(LONG);

    IsoMessage sent = atA.receive().orElseThrow();
    atA.send(answerTo(sent));
    awaitReversed(id);

    Map<String, String> row = row(id);
    SortedMap<Integer, String> expected = new TreeMap<>();
    expected.put(2, StoredRequests.CARD.digits());
    expected.put(3, "000000");
    expected.put(4, "000000012345");
    expected.put(7, "1224100010");
    expected.put(11, advice(id).get("stan"));
    expected.put(12, "150817");
    expected.put(13, "1223");
    expected.put(32, "00000123456");
    expected.put(37, "REF000000001");
    expected.put(41, "TERM0001");
    expected.put(42, "SAMPLE MERCHANT");
    expected.put(49, "840");
    expected.put(
        90, "0100" + row.get("issuer_stan") + "1224100000" + "00000123456" + "0".repeat(11));
    assertThat(sent.mti()).isEqualTo(Mti.REVERSAL_ADVICE);
    assertThat(Wire.fields(sent).keySet()).isEqualTo(expected.keySet());
    // A boolean, so that a failure can't print the card number.
    assertThat(Wire.fields(sent).equals(expected)).as("the fields are as expected").isTrue();
    assertThat(row).containsEntry("response_code", "68");
    Await.until("the log line", () -> !logs.all().isEmpty());
    assertThat(logs.all()).containsExactly(line("advice_confirmed", id, 1) + " rc=00");
  }

  /** The attempt is in the database before the issuer sees it, so a crash can't hide it. */
  @Test
  void attemptIsCounted_beforeTheAdviceIsSent() throws Exception {
    long id = timedOut("BANK_A");
    open(LONG);

    IsoMessage sent = atA.receive().orElseThrow();

    assertThat(advice(id)).containsEntry("attempts", "1").containsEntry("state", "PENDING");
    atA.send(answerTo(sent));
    awaitReversed(id);
  }

  @Test
  void adviceForAnApproval_carriesItsAuthorizationCode() throws Exception {
    long id = timedOut("BANK_A");
    server.run(
        "UPDATE journal SET state = 'REVERSING', response_code = '00', auth_code = 'ZX81QL'"
            + " WHERE id = "
            + id);
    open(LONG);

    IsoMessage sent = atA.receive().orElseThrow();
    atA.send(answerTo(sent));

    assertThat(sent.get(Field.AUTHORIZATION_CODE)).contains("ZX81QL");
    awaitReversed(id);
  }

  @Test
  void unansweredAdvice_isRepeatedAs0421_withTheSameFields() throws Exception {
    long id = timedOut("BANK_A");
    open(SHORT);
    IsoMessage first = atA.receive().orElseThrow();
    awaitLine("advice_unanswered");
    assertThat(logs.all()).containsExactly(line("advice_unanswered", id, 1) + " reason=timeout");
    atA.assertNothingArrivesFor(QUIET);

    clock.advance(LEASE);
    IsoMessage second = atA.receive().orElseThrow();
    // The last one waits for long, or a slow machine could give it up before its answer comes.
    workers.close();
    config = IssuerLinkConfig.builder().answerTimeout(LONG).adviceLease(LEASE).build();
    clock.advance(LEASE);
    startWorkers();
    IsoMessage third = atA.receive().orElseThrow();
    atA.send(answerTo(third));

    assertThat(first.mti()).isEqualTo(Mti.REVERSAL_ADVICE);
    assertThat(second.mti()).isEqualTo(Mti.REVERSAL_ADVICE_REPEAT);
    assertThat(third.mti()).isEqualTo(Mti.REVERSAL_ADVICE_REPEAT);
    assertSameFields(second, first);
    assertSameFields(third, first);
    awaitReversed(id);
    assertThat(advice(id)).containsEntry("attempts", "3");
  }

  /** The 0430 to the 0420 arrives while the 0421 waits. */
  @Test
  void lateAnswerToTheFirstAttempt_confirmsTheAdvice() throws Exception {
    long id = timedOut("BANK_A");
    open(SHORT);
    IsoMessage first = atA.receive().orElseThrow();
    awaitLine("advice_unanswered");
    workers.close();
    config = IssuerLinkConfig.builder().answerTimeout(LONG).adviceLease(LEASE).build();
    clock.advance(LEASE);
    startWorkers();
    assertThat(atA.receive()).isPresent();

    atA.send(answerTo(first));

    awaitReversed(id);
  }

  @Test
  void restartBetweenTheClaimAndTheAnswer_sendsTheAdviceAgain() throws Exception {
    long id = timedOut("BANK_A");
    open(LONG);
    IsoMessage first = atA.receive().orElseThrow();
    workers.close();
    assertThat(advice(id)).containsEntry("state", "PENDING");
    startWorkers();
    // The claim of the first run still counts.
    atA.assertNothingArrivesFor(QUIET);

    clock.advance(LEASE);
    IsoMessage second = atA.receive().orElseThrow();
    atA.send(answerTo(second));

    assertThat(second.mti()).isEqualTo(Mti.REVERSAL_ADVICE_REPEAT);
    assertSameFields(second, first);
    awaitReversed(id);
  }

  @Test
  void issuerThatHasTheAdviceAlready_confirmsItWith94() throws Exception {
    long id = timedOut("BANK_A");
    open(LONG);

    atA.send(refusal(answerTo(atA.receive().orElseThrow()), "94"));

    awaitReversed(id);
    assertThat(advice(id)).containsEntry("response_code", "94");
  }

  @ParameterizedTest
  @ValueSource(strings = {"05", "12", "30", "68", "91", "96"})
  void refusedAdvice_staysInTheQueue_andIsRepeated(String code) throws Exception {
    long id = timedOut("BANK_A");
    open(LONG);
    atA.send(refusal(answerTo(atA.receive().orElseThrow()), code));
    awaitLine("advice_refused");
    assertThat(logs.all()).containsExactly(line("advice_refused", id, 1) + " rc=" + code);
    atA.assertNothingArrivesFor(QUIET);
    assertThat(advice(id)).containsEntry("state", "PENDING");
    assertThat(row(id)).containsEntry("state", "TIMED_OUT");

    clock.advance(LEASE);
    IsoMessage second = atA.receive().orElseThrow();
    assertThat(second.mti()).isEqualTo(Mti.REVERSAL_ADVICE_REPEAT);
    assertThat(advice(id)).containsEntry("refusals", "1");
    atA.send(answerTo(second));
    awaitReversed(id, 1);
  }

  /**
   * Such a code makes the {@code 0430} invalid, so the advice waits on as if nothing had come
   * (docs/design.md section 36).
   */
  @Test
  void codeThatTheSwitchDoesNotKnow_isNoAnswer_andNoRefusal() throws Exception {
    long id = timedOut("BANK_A");
    open(LONG);
    try (Logs answers = Logs.of(IssuerHandler.class)) {
      IsoMessage advice = atA.receive().orElseThrow();
      SortedMap<Integer, String> fields = Wire.fields(answerTo(advice));
      fields.put(39, "57");
      atA.send(TestMessages.frame(Wire.message("0430", fields)));
      Await.until(
          "the code to be read",
          () -> !answers.lines(Level.WARNING, "event=invalid_response ").isEmpty());
      assertThat(answers.lines(Level.WARNING, "event=invalid_response "))
          .singleElement()
          .asString()
          .endsWith(" violations=39:BAD_FORMAT");
      assertThat(logs.all()).as("lines about the advice").isEmpty();

      atA.send(answerTo(advice));
    }
    awaitReversed(id);
    assertThat(advice(id)).containsEntry("attempts", "1");
  }

  /** Nine refusals are behind the first advice. The next one waits behind it. */
  @Test
  void deadLetter_isAnError_andDoesNotHoldUpTheNextAdvice() throws Exception {
    long refused = timedOut("BANK_A");
    long next = timedOut("BANK_A");
    server.run("UPDATE saf SET attempts = 9, refusals = 9 WHERE journal_id = " + refused);
    open(LONG);

    IsoMessage tenth = atA.receive().orElseThrow();
    assertThat(tenth.get(Field.STAN)).as("premise").contains(advice(refused).get("stan"));
    atA.send(refusal(answerTo(tenth), "12"));
    IsoMessage other = atA.receive().orElseThrow();
    atA.send(answerTo(other));
    awaitReversed(next);

    assertThat(other.get(Field.STAN)).contains(advice(next).get("stan"));
    assertThat(logs.lines(Level.WARNING, ""))
        .containsExactly(line("advice_refused", refused, 10) + " rc=12");
    assertThat(logs.lines(Level.SEVERE, ""))
        .containsExactly(line("dead_letter", refused, 10) + " refusals=10 rc=12");
    assertThat(advice(refused)).containsEntry("state", "DEAD_LETTER");
    assertThat(row(refused)).containsEntry("state", "TIMED_OUT");
    clock.advance(LEASE.multipliedBy(100));
    atA.assertNothingArrivesFor(QUIET);
  }

  /** The database gives no connection. Both workers ask again and again. */
  @Test
  void workersWithoutADatabase_logOneError() throws Exception {
    openLinks(LONG);
    Database small =
        Database.open(server.config().poolSize(1).connectionWait(SHORTEST_WAIT).build());
    try (small;
        Logs store = Logs.ofEveryLevel(SafStore.class)) {
      SafStore failing = new SafStore(small, journal, clock, LIMITS, () -> 0);
      try (java.sql.Connection taken = small.connection()) {
        assertThat(taken.isValid(1)).isTrue();
        workers =
            SafWorkers.start(
                List.of("BANK_A", "BANK_B").stream()
                    .map(id ->
                        new SafWorker(
                            id,
                            links.get(id).orElseThrow()::tryAcquireAdvice,
                            failing,
                            StoredRequests.VAULT,
                            config))
                    .toList());
        for (String issuer : List.of("BANK_A", "BANK_B")) {
          Await.until(
              "failures of " + issuer,
              () ->
                  store.all().stream()
                          .filter(line -> line.contains(" issuer=" + issuer + " "))
                          .count()
                      >= 3);
        }
        assertThat(store.lines(Level.SEVERE, "")).hasSize(1);
      }
      Await.until(
          "the claims to work again",
          () -> !store.lines(Level.INFO, "event=claims_work_again failed=").isEmpty());
      workers.close();
    }
  }

  @Test
  void linkThatBreaksWhileTheAdviceWaits_leavesItInTheQueue() throws Exception {
    long id = timedOut("BANK_A");
    open(LONG);
    assertThat(atA.receive()).isPresent();

    atA.hangUp();
    awaitLine("advice_unanswered");
    assertThat(logs.all()).containsExactly(line("advice_unanswered", id, 1) + " reason=link_lost");
    atA = issuerA.acceptUp();
    clock.advance(LEASE);
    IsoMessage second = atA.receive().orElseThrow();
    atA.send(answerTo(second));

    assertThat(second.mti()).isEqualTo(Mti.REVERSAL_ADVICE_REPEAT);
    awaitReversed(id);
  }

  /** Nobody hears an advice while the link is down, so none is counted as sent. */
  @Test
  void whileTheLinkIsDown_noAttemptIsCounted() throws Exception {
    openLinks(LONG);
    issuerA.close();
    atA.hangUp();
    Await.until(
        "the link to be down",
        () -> {
          Optional<Place> place = links.get("BANK_A").orElseThrow().tryAcquire();
          place.ifPresent(Place::close);
          return place.isEmpty();
        });
    long atTheOther = timedOut("BANK_B");
    long waiting = timedOut("BANK_A");
    AtomicLong looks = new AtomicLong();
    workers =
        SafWorkers.start(
            List.of(
                worker(
                    "BANK_A",
                    () -> {
                      looks.incrementAndGet();
                      return links.get("BANK_A").orElseThrow().tryAcquireAdvice();
                    }),
                worker("BANK_B")));

    atB.send(answerTo(atB.receive().orElseThrow()));
    awaitReversed(atTheOther);
    Await.until("the worker to look again", () -> looks.get() >= 3);

    assertThat(advice(waiting)).containsEntry("attempts", "0").containsEntry("state", "PENDING");
  }

  /** It can be reached, but nobody knows whether it hears anything. */
  @Test
  void whileTheIssuerAnswersNoEcho_noAttemptIsCounted_andThenTheAdviceGoesOut() throws Exception {
    openLinks(LONG);
    atA.hangUp();
    atA = issuerA.accept();
    IsoMessage echo = atA.receive().orElseThrow();
    long id = timedOut("BANK_A");
    AtomicLong looks = new AtomicLong();
    workers =
        SafWorkers.start(
            List.of(
                worker(
                    "BANK_A",
                    () -> {
                      looks.incrementAndGet();
                      return links.get("BANK_A").orElseThrow().tryAcquireAdvice();
                    })));
    Await.until("the worker to look again", () -> looks.get() >= 3);
    assertThat(advice(id)).containsEntry("attempts", "0").containsEntry("state", "PENDING");
    atA.assertNothingArrivesFor(QUIET);

    atA.send(answerTo(echo));

    IsoMessage sent = atA.receive().orElseThrow();
    assertThat(sent.mti()).as("the first attempt").isEqualTo(Mti.REVERSAL_ADVICE);
    assertThat(advice(id)).containsEntry("attempts", "1");
    atA.send(answerTo(sent));
    awaitReversed(id);
  }

  /** A link that is closing still gives a place for a moment. */
  @Test
  void adviceThatNeverLeft_staysInTheQueue_andTheNextOneIsNotClaimed() throws Exception {
    config = IssuerLinkConfig.builder().adviceIdlePause(LONG).build();
    long id = timedOut("BANK_A");
    long next = timedOut("BANK_A");
    InFlight.Requests closing = TestLinks.proven(TestLinks.inFlight(1).newConnection());
    CountDownLatch askedAgain = new CountDownLatch(2);
    SafWorker worker =
        worker(
            "BANK_A",
            () -> {
              askedAgain.countDown();
              return closing.tryAcquireAdvice(_ -> SendResult.NOT_SENT);
            });
    workers = SafWorkers.start(List.of(worker));

    awaitLine("advice_unanswered");

    assertThat(askedAgain.await(QUIET.toMillis(), TimeUnit.MILLISECONDS)).as("no pause").isFalse();
    assertThat(logs.all()).containsExactly(line("advice_unanswered", id, 1) + " reason=not_sent");
    assertThat(advice(id)).containsEntry("state", "PENDING").containsEntry("refusals", "0");
    assertThat(advice(next)).containsEntry("attempts", "0");
  }

  /** A purchase with the same trace number waits on the same connection. */
  @Test
  void traceNumberStillInUse_isTriedAgain() throws Exception {
    long id = timedOut("BANK_A");
    openLinks(LONG);
    IsoMessage purchase = Authorizations.request(Integer.parseInt(advice(id).get("stan")));
    Thread handler =
        Thread.startVirtualThread(() -> {
          try (Place place = links.get("BANK_A").orElseThrow().tryAcquire().orElseThrow()) {
            var _ = place.exchange(purchase, LONG);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    assertThat(atA.receive().orElseThrow().mti()).isEqualTo(Mti.AUTHORIZATION_REQUEST);
    startWorkers();

    awaitLine("advice_unanswered");
    assertThat(logs.all())
        .containsExactly(line("advice_unanswered", id, 1) + " reason=stan_in_use");
    atA.assertNothingArrivesFor(QUIET);

    atA.send(answerTo(purchase));
    assertThat(handler.join(Duration.ofSeconds(20))).isTrue();
    clock.advance(LEASE);
    atA.send(answerTo(atA.receive().orElseThrow()));
    awaitReversed(id);
  }

  /** The issuer has undone it, but the switch can't say so: it must ask again. */
  @Test
  void confirmationThatCantBeStored_isAskedForAgain() throws Exception {
    long id = timedOut("BANK_A");
    open(LONG);
    IsoMessage first = atA.receive().orElseThrow();
    server.run(
        "CREATE TRIGGER refuse BEFORE UPDATE ON journal FOR EACH ROW EXECUTE FUNCTION refuse()");
    try (Logs store = Logs.of(SafStore.class)) {
      atA.send(answerTo(first));
      Await.until("the failure", () -> !store.all().isEmpty());
    }
    assertThat(advice(id)).containsEntry("state", "PENDING");
    assertThat(row(id)).containsEntry("state", "TIMED_OUT");
    server.run("DROP TRIGGER refuse ON journal");

    clock.advance(LEASE);
    IsoMessage second = atA.receive().orElseThrow();
    // Only now is the worker surely past the first attempt.
    assertThat(logs.all()).as("not confirmed").isEmpty();
    atA.send(answerTo(second));

    assertThat(second.mti()).isEqualTo(Mti.REVERSAL_ADVICE_REPEAT);
    awaitReversed(id);
  }

  @Test
  void cardThatCantBeRead_doesNotStopTheOthers() throws Exception {
    long unreadable = timedOut("BANK_A");
    long good = timedOut("BANK_A");
    // The bytes of another row: they are bound to that one.
    server.run(
        "UPDATE journal SET pan_ciphertext = (SELECT pan_ciphertext FROM journal WHERE id = "
            + good
            + ") WHERE id = "
            + unreadable);
    open(LONG);

    IsoMessage sent = atA.receive().orElseThrow();
    atA.send(answerTo(sent));
    awaitReversed(good);

    assertThat(sent.get(Field.STAN)).contains(advice(good).get("stan"));
    assertThat(logs.lines(Level.SEVERE, "event="))
        .containsExactly(line("advice_unreadable", unreadable, 1));
    assertThat(advice(unreadable)).containsEntry("state", "PENDING").containsEntry("refusals", "0");
  }

  static List<Throwable> faults() {
    return List.of(
        new IllegalStateException("a fault of the test"), new LinkageError("a fault of the test"));
  }

  @ParameterizedTest
  @MethodSource("faults")
  void faultInTheWorker_isLogged_andItGoesOn(Throwable fault) throws Exception {
    long id = timedOut("BANK_A");
    openLinks(LONG);
    AtomicBoolean failed = new AtomicBoolean();
    workers =
        SafWorkers.start(
            List.of(
                worker(
                    "BANK_A",
                    () -> {
                      if (failed.compareAndSet(false, true)) {
                        throwUnchecked(fault);
                      }
                      return links.get("BANK_A").orElseThrow().tryAcquireAdvice();
                    })));

    atA.send(answerTo(atA.receive().orElseThrow()));

    awaitReversed(id);
    assertThat(logs.lines(Level.SEVERE, "event="))
        .containsExactly("event=bug issuer=BANK_A error=" + fault.getClass().getName());
  }

  private static void throwUnchecked(Throwable fault) {
    switch (fault) {
      case Error error -> throw error;
      case RuntimeException exception -> throw exception;
      default -> throw new AssertionError(fault);
    }
  }

  /** Purchases without an answer hold every place, which is when reversals are needed most. */
  @Test
  void issuerThatIsFull_stillGetsItsAdvice() throws Exception {
    long id = timedOut("BANK_A");
    openLinks(LONG);
    IssuerLink link = links.get("BANK_A").orElseThrow();
    try (Place purchase = link.tryAcquire().orElseThrow()) {
      assertThat(purchase).isNotNull();
      assertThat(link.tryAcquire()).as("another purchase").isEmpty();
      startWorkers();

      atA.send(answerTo(atA.receive().orElseThrow()));

      awaitReversed(id);
    }
  }

  /** So that over a new connection the 0420 is not read before what the old one left. */
  @Test
  void nothingIsSent_beforeTheIssuerHadItsTime() throws Exception {
    TestClock early = new TestClock(FORWARDED_AT.plusSeconds(1));
    Authorization request = StoredRequests.next();
    Journal atOnce = new Journal(database, early, ISSUER_TIME);
    long id = ((Inserted) atOnce.insertForwarded(request, "BANK_A", FORWARDED_AT)).id();
    assertThat(atOnce.timeOut(id, ReversalReason.LINK_LOST)).isEqualTo(new ChangeResult.Changed());
    openLinks(LONG);
    SafStore store = new SafStore(database, atOnce, early, LIMITS, () -> 0);
    workers =
        SafWorkers.start(
            List.of(
                new SafWorker(
                    "BANK_A",
                    links.get("BANK_A").orElseThrow()::tryAcquireAdvice,
                    store,
                    StoredRequests.VAULT,
                    config)));
    early.advance(Duration.ofSeconds(9).minusMillis(1));
    atA.assertNothingArrivesFor(QUIET);

    early.advance(Duration.ofMillis(1));
    atA.send(answerTo(atA.receive().orElseThrow()));

    awaitReversed(id);
  }

  @Test
  void issuerThatIsSilent_holdsUpOnlyItsOwn() throws Exception {
    long silent = timedOut("BANK_A");
    long first = timedOut("BANK_B");
    long second = timedOut("BANK_B");
    open(LONG);
    assertThat(atA.receive()).as("the worker of A waits").isPresent();

    atB.send(answerTo(atB.receive().orElseThrow()));
    atB.send(answerTo(atB.receive().orElseThrow()));

    awaitReversed(first);
    awaitReversed(second);
    assertThat(row(silent)).containsEntry("state", "TIMED_OUT");
  }
}
