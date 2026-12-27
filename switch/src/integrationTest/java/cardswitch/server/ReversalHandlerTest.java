package cardswitch.server;

import static cardswitch.server.Authorizations.answerTo;
import static cardswitch.server.Authorizations.refusal;
import static cardswitch.server.Authorizations.with;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Wire;
import cardswitch.iso.card.TestCards;
import cardswitch.server.InFlight.Place;
import cardswitch.server.RequestsInHand.Settled;
import cardswitch.server.card.PanVault;
import cardswitch.server.card.ProtectedPan;
import cardswitch.server.card.TestKeys;
import cardswitch.server.journal.Database;
import cardswitch.server.journal.IdempotencyKey;
import cardswitch.server.journal.Journal;
import cardswitch.server.journal.Reversal;
import cardswitch.server.journal.ReversalResult;
import cardswitch.server.journal.TestDatabase;
import java.io.IOException;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Section 32 of docs/design.md, with a real acquirer connection, a real database and an issuer that
 * does what the test says. No SAF worker runs, so an advice stays as it was queued. Each test has a
 * request of its own.
 *
 * <p>The races are forced: {@link #pauseAfter} stops a statement when its rows are written but not
 * committed, and the other side then waits for it.
 */
@Timeout(60)
class ReversalHandlerTest {

  /** Longer than any test runs: a wait that ends was ended by something else. */
  private static final Duration LONG = Duration.ofMinutes(5);

  private static final Instant NOW = Instant.parse("2026-12-24T10:00:00.750Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  /** How long a test looks for a message that must not come. A correct switch can't fail it. */
  private static final Duration QUIET = Duration.ofMillis(200);

  private static final int PLACES = 2;
  private static final AtomicInteger STAN = new AtomicInteger();
  private static final PanVault VAULT = TestKeys.vault();

  private static TestDatabase server;
  private static Database database;

  // Two counters, because the link and the acquirer connect at the same time: the acquirer is 2.
  private final AtomicLong linkIds = new AtomicLong(100);
  private final AtomicLong connectionIds = new AtomicLong(1);
  private final Logs logs = Logs.of(ReversalHandler.class);
  private final HeldMap handlers = new HeldMap();
  private Duration timeForRounds = LONG;
  private ScriptedIssuer issuer;
  private IssuerLinks links;
  private AcquirerListener listener;
  private Peer acquirer;
  private Peer atIssuer;

  @BeforeAll
  static void openDatabase() throws Exception {
    server = TestDatabase.create();
    // Long limits: the races hold a lock until both sides wait for it.
    database =
        Database.open(
            server
                .config()
                .lockTimeout(Duration.ofSeconds(30))
                .statementTimeout(Duration.ofSeconds(40))
                .socketTimeout(Duration.ofSeconds(50))
                .build());
    server.run("INSERT INTO issuer VALUES ('BANK_A', '127.0.0.1', 9001)");
    server.run(
        "CREATE FUNCTION refuse() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$");
    server.run(
        "CREATE FUNCTION skip() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN RETURN NULL; END $$");
    server.run(
        "CREATE FUNCTION pause() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN PERFORM pg_advisory_xact_lock(15); RETURN NULL; END $$");
  }

  @AfterAll
  static void closeDatabase() {
    database.close();
  }

  @BeforeEach
  void startIssuer() throws IOException {
    issuer = new ScriptedIssuer();
  }

  @AfterEach
  void endEverything() throws Exception {
    logs.close();
    acquirer.close();
    atIssuer.close();
    listener.close();
    assertThat(listener.isTerminated()).as("no thread of the port is left").isTrue();
    int free = links.get("BANK_A").orElseThrow().freePlaces();
    links.close();
    issuer.close();
    for (String table : List.of("journal", "saf", "reversal")) {
      server.run("DROP TRIGGER IF EXISTS test ON " + table);
    }
    assertThat(free).as("free places at the end").isEqualTo(PLACES);
  }

  /** Opens the acquirer port and the link, and waits until both are up. */
  private void open() throws IOException {
    IssuerLinkConfig config = TestLinks.quick().maxInFlight(PLACES).build();
    links =
        IssuerLinks.open(
            List.of(issuer.address("BANK_A")), config, CLOCK, linkIds::incrementAndGet);
    Journal journal = journal();
    RequestsInHand inHand = new RequestsInHand(LONG, handlers);
    AuthorizationHandler authorizations =
        new AuthorizationHandler(
            card -> Optional.of("BANK_A"),
            id -> links.get(id).flatMap(IssuerLink::tryAcquire),
            journal,
            VAULT,
            inHand,
            CLOCK,
            LONG);
    listener =
        AcquirerListener.open(
            SwitchConfig.builder().port(0).drainTimeout(Duration.ofMillis(500)).build(),
            new AcquirerHandler(
                CLOCK, authorizations, new ReversalHandler(journal, VAULT, inHand, timeForRounds)),
            connectionIds::incrementAndGet,
            socket -> {});
    acquirer = Peer.connect(listener.port());
    atIssuer = issuer.acceptUp();
    Await.until(
        "the link to be up",
        () -> {
          Optional<Place> place = links.get("BANK_A").orElseThrow().tryAcquire();
          place.ifPresent(Place::close);
          return place.isPresent();
        });
  }

  private static Journal journal() {
    return new Journal(database, CLOCK, Duration.ofSeconds(10));
  }

  /** The requests in hand. A test can hold up the next handler that takes its own key out. */
  @SuppressWarnings("serial") // Never serialized.
  private static final class HeldMap
      extends ConcurrentHashMap<IdempotencyKey, CompletableFuture<Optional<Settled>>> {

    private final AtomicReference<Hold> next = new AtomicReference<>();

    /** The next handler waits at its end until it is let go; those after it don't. */
    Hold holdNext() {
      Hold hold = new Hold(new CountDownLatch(1), new CountDownLatch(1));
      next.set(hold);
      return hold;
    }

    @Override
    public boolean remove(Object key, Object value) {
      Hold hold = next.getAndSet(null);
      if (hold != null) {
        hold.arrived().countDown();
        await(hold.letGo());
      }
      return super.remove(key, value);
    }
  }

  private record Hold(CountDownLatch arrived, CountDownLatch letGo) {}

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(50, TimeUnit.SECONDS)).as("opened in time").isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
  }

  /** The sample 0100 with a trace number of its own. */
  private static IsoMessage newRequest() {
    return Authorizations.request(STAN.incrementAndGet());
  }

  /** An 0400 for that 0100, with a trace number of its own. */
  private static IsoMessage reversalOf(IsoMessage request) {
    return reversalOf(request, Authorizations.stan(STAN.incrementAndGet()));
  }

  private static IsoMessage reversalOf(IsoMessage request, String stan) {
    SortedMap<Integer, String> fields = Wire.fields(request);
    String acquirerId = fields.get(32);
    fields.put(
        90,
        "0100"
            + fields.get(11)
            + fields.get(7)
            + "0".repeat(11 - acquirerId.length())
            + acquirerId
            + "0".repeat(11));
    fields.put(11, stan);
    fields.put(7, "1224095959");
    return Authorizations.decode(Mti.REVERSAL_REQUEST, fields);
  }

  private static String stanIn(IsoMessage message) {
    return message.get(Field.STAN).orElseThrow();
  }

  private static List<Map<String, String>> rows(IsoMessage request) {
    return server.rows("SELECT * FROM journal WHERE stan = '" + stanIn(request) + "'");
  }

  private static Map<String, String> row(IsoMessage request) {
    List<Map<String, String>> rows = rows(request);
    assertThat(rows).as("rows of the request").hasSize(1);
    return rows.getFirst();
  }

  private static List<String> events(IsoMessage request) {
    return server
        .rows(
            "SELECT concat(event, ':' || coalesce(from_state, 'new') || '>' || to_state,"
                + " ' ' || detail) AS what FROM journal_event WHERE journal_id = "
                + row(request).get("id")
                + " ORDER BY id")
        .stream()
        .map(event -> event.get("what"))
        .toList();
  }

  private static List<Map<String, String>> advices(IsoMessage request) {
    return server.rows("SELECT * FROM saf WHERE journal_id = " + row(request).get("id"));
  }

  /** The rows of the 0400 itself. */
  private static List<Map<String, String>> stored(IsoMessage reversal) {
    return server.rows("SELECT * FROM reversal WHERE stan = '" + stanIn(reversal) + "'");
  }

  private static void assertStoredFor(IsoMessage reversal, IsoMessage request) {
    assertThat(stored(reversal))
        .singleElement()
        .satisfies(row ->
            assertThat(row)
                .containsEntry("acquirer_id", "00000123456")
                .containsEntry("transmitted_at", "2026-12-24 09:59:59+00")
                .containsEntry("journal_id", row(request).get("id"))
                .containsEntry("received_at", "2026-12-24 10:00:00.75+00"));
  }

  private static void assertAdvice(IsoMessage request, String reason, String dueAt) {
    assertThat(advices(request))
        .singleElement()
        .satisfies(advice ->
            assertThat(advice)
                .containsEntry("state", "PENDING")
                .containsEntry("reason", reason)
                .containsEntry("issuer_id", "BANK_A")
                .containsEntry("transmitted_at", "2026-12-24 10:00:00+00")
                .containsEntry("attempts", "0")
                .containsEntry("next_attempt_at", dueAt));
  }

  private static void assertCode(IsoMessage answer, IsoMessage request, String code) {
    Mti type = request.mti().response().orElseThrow();
    assertThat(answer.mti()).isEqualTo(type);
    for (Field field : type.echoedFields()) {
      assertThat(answer.get(field)).as("field " + field.number()).isEqualTo(request.get(field));
    }
    assertThat(answer.get(Field.RESPONSE_CODE)).contains(code);
  }

  private void assertAcquirerGetsNothing() throws IOException {
    acquirer.assertNothingArrivesFor(QUIET);
  }

  private void assertIssuerGotNothing() throws IOException {
    atIssuer.assertNothingArrivesFor(QUIET);
  }

  private void awaitWorkDone() {
    Await.until(
        "the handlers to end",
        () -> listener.connections().stream().allMatch(c -> c.messagesInHand() == 0));
  }

  private static String line(String event, IsoMessage reversal) {
    return "event=" + event + " conn=2 mti=0400 stan=" + stanIn(reversal);
  }

  private static String lineWithId(String event, IsoMessage reversal, IsoMessage request) {
    return line(event, reversal) + " id=" + row(request).get("id");
  }

  /** What the original is when its reversal comes. */
  private enum Original {
    APPROVED,
    FORWARDED,
    TIMED_OUT,
    REVERSING,
    REVERSED,
    DECLINED,
    REFUSED,
    NOT_THERE
  }

  /** Brings a new request to that state, as far as the messages can. */
  private IsoMessage original(Original state) throws Exception {
    IsoMessage request = newRequest();
    if (state == Original.NOT_THERE) {
      return request;
    }
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    switch (state) {
      case FORWARDED -> {}
      case DECLINED -> atIssuer.send(refusal(answerTo(sent), "51"));
      case TIMED_OUT -> atIssuer.send(refusal(answerTo(sent), "68"));
      default -> atIssuer.send(answerTo(sent));
    }
    if (state != Original.FORWARDED) {
      assertThat(acquirer.receive()).isPresent();
    }
    switch (state) {
      case REVERSING, REVERSED -> {
        acquirer.send(reversalOf(request));
        assertThat(acquirer.receive()).isPresent();
        if (state == Original.REVERSED) {
          change(request, "state = 'REVERSED'");
        }
      }
      // The link did not take it. The row keeps the number that it was going to be sent with.
      case REFUSED -> change(request, "state = 'REFUSED', response_code = '91', auth_code = NULL");
      default -> {}
    }
    assertThat(row(request)).as("premise").containsEntry("state", state.name());
    assertThat(row(request).get("issuer_stan")).as("premise").isNotNull();
    return request;
  }

  private static void change(IsoMessage request, String set) throws Exception {
    server.run("UPDATE journal SET " + set + " WHERE stan = '" + stanIn(request) + "'");
  }

  /** From now on that step fails in the database itself, and leaves nothing. */
  private static void refuse(String table) throws Exception {
    server.run(
        "CREATE TRIGGER test BEFORE INSERT ON "
            + table
            + " FOR EACH ROW EXECUTE FUNCTION refuse()");
  }

  /**
   * From now on a statement that writes such a row stops before its commit, for as long as {@link
   * #hold} has the lock.
   */
  private static void pauseAfter(String step, String table, String when) throws Exception {
    server.run(
        "CREATE TRIGGER test AFTER "
            + step
            + " ON "
            + table
            + " FOR EACH ROW WHEN ("
            + when
            + ") EXECUTE FUNCTION pause()");
  }

  private static void hold(Connection holder) throws Exception {
    holder.setAutoCommit(false);
    TestDatabase.run(holder, "SELECT pg_advisory_xact_lock(15)");
  }

  private static void awaitWaiting(int count) {
    Await.until(count + " to wait", () -> server.waitingForALock() == count);
  }

  @Test
  void approvedOriginal_isReversing_andItsAdviceIsDueAtOnce() throws Exception {
    open();
    IsoMessage request = original(Original.APPROVED);
    IsoMessage reversal = reversalOf(request);
    Map<String, String> expected = row(request);

    acquirer.send(reversal);
    IsoMessage answer = acquirer.receive().orElseThrow();

    // Read over another connection right after the answer: all of it is committed.
    expected.put("state", "REVERSING");
    assertThat(row(request)).isEqualTo(expected);
    assertAdvice(request, "acquirer_reversal", "2026-12-24 10:00:00.75+00");
    assertStoredFor(reversal, request);
    assertThat(events(request))
        .containsExactly(
            "received:new>FORWARDED",
            "state_changed:FORWARDED>APPROVED",
            "state_changed:APPROVED>REVERSING acquirer_reversal");
    assertCode(answer, reversal, "00");
    assertThat(answer.has(Field.AUTHORIZATION_CODE)).isFalse();
    assertThat(logs.all()).isEmpty();
  }

  /** The issuer gets its ten seconds, and the handler that waits for it sends nothing. */
  @Test
  void waitingOriginal_isTimedOut_andTheAnswerOfTheIssuerChangesNothing() throws Exception {
    open();
    IsoMessage request = newRequest();
    // The copy waits for the first, and must not hear of an approval either.
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    acquirer.send(request);
    IsoMessage reversal = reversalOf(request);

    acquirer.send(reversal);

    assertCode(acquirer.receive().orElseThrow(), reversal, "00");
    assertThat(row(request))
        .containsEntry("state", "TIMED_OUT")
        .containsEntry("response_code", "68");
    assertAdvice(request, "acquirer_reversal", "2026-12-24 10:00:10+00");
    assertStoredFor(reversal, request);

    atIssuer.send(answerTo(sent));
    awaitWorkDone();

    assertAcquirerGetsNothing();
    assertThat(row(request)).containsEntry("state", "TIMED_OUT").containsEntry("auth_code", null);
    assertThat(advices(request)).hasSize(1);
    assertThat(events(request))
        .containsExactly(
            "received:new>FORWARDED",
            "state_changed:FORWARDED>TIMED_OUT acquirer_reversal",
            "lost_race wanted FORWARDED to APPROVED");
  }

  @ParameterizedTest
  @EnumSource(names = {"TIMED_OUT", "REVERSING", "REVERSED", "DECLINED", "REFUSED"})
  void originalWithNothingToDo_staysAsItIs_andTheAcquirerGets00(Original state) throws Exception {
    open();
    IsoMessage request = original(state);
    IsoMessage reversal = reversalOf(request);
    Map<String, String> before = row(request);
    List<String> eventsBefore = events(request);
    List<Map<String, String>> advicesBefore = advices(request);
    boolean hasNothingToReverse = state == Original.DECLINED || state == Original.REFUSED;
    if (state != Original.REVERSED) {
      assertThat(advicesBefore).as("premise").hasSize(hasNothingToReverse ? 0 : 1);
    }

    acquirer.send(reversal);

    assertCode(acquirer.receive().orElseThrow(), reversal, "00");
    assertThat(row(request)).isEqualTo(before);
    assertThat(events(request)).isEqualTo(eventsBefore);
    assertThat(advices(request)).isEqualTo(advicesBefore);
    assertStoredFor(reversal, request);
  }

  /** The authorization does not know that its advice was given up. */
  @ParameterizedTest
  @EnumSource(names = {"TIMED_OUT", "REVERSING"})
  void originalWithADeadLetter_getsTheSameAnswersAsBefore(Original state) throws Exception {
    open();
    IsoMessage request = original(state);
    acquirer.send(request);
    IsoMessage copyBefore = acquirer.receive().orElseThrow();
    server.run(
        "UPDATE saf SET state = 'DEAD_LETTER', attempts = 10, refusals = 10, response_code = '30'"
            + " WHERE journal_id = "
            + row(request).get("id"));
    Map<String, String> before = row(request);
    List<Map<String, String>> advicesBefore = advices(request);
    IsoMessage reversal = reversalOf(request);

    acquirer.send(request);
    IsoMessage copyAfter = acquirer.receive().orElseThrow();
    acquirer.send(reversal);

    assertCode(acquirer.receive().orElseThrow(), reversal, "00");
    assertThat(Wire.fields(copyAfter).equals(Wire.fields(copyBefore)))
        .as("the copy gets the same answer")
        .isTrue();
    assertThat(row(request)).isEqualTo(before);
    assertThat(advices(request)).isEqualTo(advicesBefore);
    assertStoredFor(reversal, request);
    assertIssuerGotNothing();
  }

  @Test
  void originalThatIsNotThere_isStoredAsRefused_withTheFieldsOfTheReversal() throws Exception {
    open();
    IsoMessage request = original(Original.NOT_THERE);
    IsoMessage reversal = reversalOf(request);

    acquirer.send(reversal);

    assertCode(acquirer.receive().orElseThrow(), reversal, "00");
    Map<String, String> row = row(request);
    assertThat(row)
        .containsEntry("acquirer_id", "00000123456")
        .containsEntry("transmitted_at", "2026-12-23 09:38:17+00")
        .containsEntry("state", "REFUSED")
        .containsEntry("response_code", "91")
        .containsEntry("processing_code", "000000")
        .containsEntry("amount", "12345")
        .containsEntry("currency", "840")
        .containsEntry("local_time", "150817")
        .containsEntry("local_date", "1223")
        .containsEntry("rrn", "REF000000001")
        .containsEntry("terminal_id", "TERM0001")
        .containsEntry("merchant_id", "SAMPLE MERCHANT")
        .containsEntry("issuer_id", null)
        .containsEntry("issuer_stan", null)
        .containsEntry("received_at", "2026-12-24 10:00:00.75+00");
    // Bound to the 0100, not to the 0400.
    IdempotencyKey key =
        new IdempotencyKey("123456", stanIn(request), Instant.parse("2026-12-23T09:38:17Z"));
    ProtectedPan pan =
        new ProtectedPan(
            row.get("pan_masked"),
            HexFormat.of().parseHex(row.get("pan_ciphertext").substring(2)),
            HexFormat.of().parseHex(row.get("pan_hash").substring(2)),
            1);
    assertThat(VAULT.reveal(pan, key.panContext()).equals(request.pan().orElseThrow()))
        .as("the card can be read back")
        .isTrue();
    assertThat(events(request)).containsExactly("reversed_before_request:new>REFUSED");
    assertThat(advices(request)).isEmpty();
    assertStoredFor(reversal, request);
    assertThat(logs.all()).containsExactly(line("reversed_before_request", reversal));
  }

  @Test
  void requestAfterItsReversal_gets91_andIsNeverForwarded() throws Exception {
    open();
    IsoMessage request = original(Original.NOT_THERE);
    acquirer.send(reversalOf(request));
    assertThat(acquirer.receive()).isPresent();
    Map<String, String> before = row(request);

    acquirer.send(request);

    // 94 would mean that the row doesn't hold the values of the 0100.
    assertCode(acquirer.receive().orElseThrow(), request, "91");
    assertIssuerGotNothing();
    assertThat(row(request)).isEqualTo(before);
    assertThat(advices(request)).isEmpty();
  }

  /** The 0400 has written the row, and the insert of the 0100 waits for it. */
  @Test
  void reversalAndItsRequestAtOnce_reversalFirst_theRequestIsNotForwarded() throws Exception {
    open();
    IsoMessage request = newRequest();
    IsoMessage reversal = reversalOf(request);
    pauseAfter("INSERT", "journal", "NEW.state = 'REFUSED'");
    try (Connection holder = server.connect()) {
      hold(holder);
      acquirer.send(reversal);
      awaitWaiting(1);
      acquirer.send(request);
      awaitWaiting(2);
      assertAcquirerGetsNothing();
      holder.rollback();
    }

    assertBothAnswered(reversal, "00", request, "91");
    assertIssuerGotNothing();
    assertThat(events(request)).containsExactly("reversed_before_request:new>REFUSED");
    assertStoredFor(reversal, request);
  }

  /** The 0100 has written the row, and the insert of the 0400 waits for it. */
  @Test
  void reversalAndItsRequestAtOnce_requestFirst_itIsReversed() throws Exception {
    open();
    IsoMessage request = newRequest();
    IsoMessage reversal = reversalOf(request);
    pauseAfter("INSERT", "journal", "NEW.state = 'FORWARDED'");
    try (Connection holder = server.connect()) {
      hold(holder);
      acquirer.send(request);
      awaitWaiting(1);
      acquirer.send(reversal);
      awaitWaiting(2);
      holder.rollback();
    }

    assertCode(acquirer.receive().orElseThrow(), reversal, "00");
    atIssuer.send(answerTo(atIssuer.receive().orElseThrow()));
    awaitWorkDone();
    assertAcquirerGetsNothing();
    assertThat(row(request)).containsEntry("state", "TIMED_OUT");
    assertThat(advices(request)).hasSize(1);
    assertStoredFor(reversal, request);
  }

  private void assertBothAnswered(
      IsoMessage one, String codeOfOne, IsoMessage other, String codeOfOther) throws IOException {
    List<IsoMessage> answers = new ArrayList<>();
    answers.add(acquirer.receive().orElseThrow());
    answers.add(acquirer.receive().orElseThrow());
    // They can overtake each other.
    boolean oneIsFirst = answers.getFirst().mti() == one.mti().response().orElseThrow();
    assertCode(answers.get(oneIsFirst ? 0 : 1), one, codeOfOne);
    assertCode(answers.get(oneIsFirst ? 1 : 0), other, codeOfOther);
  }

  /** The approval is written but not committed, so the 0400 still finds the row as FORWARDED. */
  @Test
  void reversalAndTheAnswerAtOnce_answerFirst_theApprovalIsReversed() throws Exception {
    open();
    IsoMessage request = newRequest();
    IsoMessage reversal = reversalOf(request);
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    pauseAfter("UPDATE", "journal", "NEW.state = 'APPROVED'");
    try (Connection holder = server.connect()) {
      hold(holder);
      atIssuer.send(answerTo(sent));
      awaitWaiting(1);
      acquirer.send(reversal);
      awaitWaiting(2);
      holder.rollback();
    }

    assertBothAnswered(reversal, "00", request, "00");
    assertThat(row(request))
        .containsEntry("state", "REVERSING")
        .containsEntry("response_code", "00");
    assertAdvice(request, "acquirer_reversal", "2026-12-24 10:00:00.75+00");
    assertThat(events(request))
        .containsExactly(
            "received:new>FORWARDED",
            "state_changed:FORWARDED>APPROVED",
            "lost_race wanted FORWARDED to TIMED_OUT",
            "state_changed:APPROVED>REVERSING acquirer_reversal");
  }

  @Test
  void reversalAndTheAnswerAtOnce_reversalFirst_theAnswerSendsNothing() throws Exception {
    open();
    IsoMessage request = newRequest();
    IsoMessage reversal = reversalOf(request);
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    pauseAfter("UPDATE", "journal", "NEW.state = 'TIMED_OUT'");
    try (Connection holder = server.connect()) {
      hold(holder);
      acquirer.send(reversal);
      awaitWaiting(1);
      atIssuer.send(answerTo(sent));
      awaitWaiting(2);
      assertAcquirerGetsNothing();
      holder.rollback();
    }

    assertCode(acquirer.receive().orElseThrow(), reversal, "00");
    awaitWorkDone();
    assertAcquirerGetsNothing();
    assertThat(row(request)).containsEntry("state", "TIMED_OUT");
    assertThat(advices(request)).hasSize(1);
  }

  /**
   * The approval is committed, but its handler has not ended yet. The copy is sent when the
   * acquirer has its 0410, so it must not join that handler and get the 00.
   *
   * @param storedBefore the 0400 is stored by an earlier try that got no answer
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void copySentAfterTheReversal_gets68_alsoWhileTheApprovalIsStillInHand(boolean storedBefore)
      throws Exception {
    open();
    IsoMessage request = newRequest();
    IsoMessage reversal = reversalOf(request);
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    Hold first = handlers.holdNext();
    try {
      atIssuer.send(answerTo(sent));
      await(first.arrived());
      assertThat(row(request)).as("premise").containsEntry("state", "APPROVED");
      if (storedBefore) {
        assertThat(
                journal()
                    .reverseApproved(
                        Long.parseLong(row(request).get("id")),
                        new Reversal(
                            new IdempotencyKey(
                                "123456", stanIn(reversal), Instant.parse("2026-12-24T09:59:59Z")),
                            handlers.keySet().iterator().next())))
            .as("premise")
            .isEqualTo(new ReversalResult.Stored());
      }
      acquirer.send(reversal);
      assertCode(acquirer.receive().orElseThrow(), reversal, "00");

      acquirer.send(request);

      assertCode(acquirer.receive().orElseThrow(), request, "68");
    } finally {
      first.letGo().countDown();
    }
    // Its own answer, late. The acquirer knows by now that the purchase is off (section 32).
    assertCode(acquirer.receive().orElseThrow(), request, "00");
    awaitWorkDone();
    assertThat(handlers).as("requests in hand").isEmpty();
    assertIssuerGotNothing();
    assertThat(advices(request)).hasSize(1);
  }

  /** It need not wait for the issuer, whose answer nobody will hear of. */
  @Test
  void copySentAfterTheReversalOfAWaitingRequest_gets68AtOnce() throws Exception {
    open();
    IsoMessage request = original(Original.FORWARDED);
    IsoMessage reversal = reversalOf(request);
    acquirer.send(reversal);
    assertCode(acquirer.receive().orElseThrow(), reversal, "00");

    acquirer.send(request);

    assertCode(acquirer.receive().orElseThrow(), request, "68");
    assertIssuerGotNothing();
    assertThat(advices(request)).hasSize(1);
  }

  /** Without its entry the waiting request would look left over, and the copy would reverse it. */
  @Test
  void refusedReversal_leavesTheWaitingRequestInHand_andACopyGetsItsApproval() throws Exception {
    open();
    IsoMessage request = newRequest();
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    IsoMessage wrong = with(reversalOf(request), Field.AMOUNT, "000000000777");
    acquirer.send(wrong);
    assertCode(acquirer.receive().orElseThrow(), wrong, "12");
    assertThat(handlers).as("requests in hand").hasSize(1);

    acquirer.send(request);
    assertAcquirerGetsNothing();
    atIssuer.send(answerTo(sent));

    assertCode(acquirer.receive().orElseThrow(), request, "00");
    assertCode(acquirer.receive().orElseThrow(), request, "00");
    assertThat(row(request)).containsEntry("state", "APPROVED");
    assertThat(advices(request)).isEmpty();
  }

  /** The same, for a reversal that may still fail. */
  @Test
  void reversalThatIsNotCommittedYet_leavesTheWaitingRequestInHand() throws Exception {
    open();
    IsoMessage request = original(Original.FORWARDED);
    IsoMessage reversal = reversalOf(request);
    pauseAfter("INSERT", "reversal", "true");
    try (Connection holder = server.connect()) {
      hold(holder);
      acquirer.send(reversal);
      awaitWaiting(1);

      assertThat(handlers).as("in hand before the commit").hasSize(1);
      holder.rollback();
    }

    assertCode(acquirer.receive().orElseThrow(), reversal, "00");
    assertThat(handlers).as("in hand after the 0410").isEmpty();
  }

  @ParameterizedTest
  @EnumSource(names = {"APPROVED", "FORWARDED", "DECLINED", "NOT_THERE"})
  void copyOfAReversal_gets00_andChangesNothing(Original state) throws Exception {
    open();
    IsoMessage request = original(state);
    IsoMessage reversal = reversalOf(request);
    acquirer.send(reversal);
    assertCode(acquirer.receive().orElseThrow(), reversal, "00");
    Map<String, String> before = row(request);
    List<String> eventsBefore = events(request);
    List<Map<String, String>> advicesBefore = advices(request);

    acquirer.send(reversal);

    assertCode(acquirer.receive().orElseThrow(), reversal, "00");
    assertThat(row(request)).isEqualTo(before);
    assertThat(events(request)).isEqualTo(eventsBefore);
    assertThat(advices(request)).isEqualTo(advicesBefore);
    assertThat(stored(reversal)).hasSize(1);
    assertThat(logs.all()).endsWith(line("duplicate_request", reversal));
  }

  /**
   * The second waits for the row of the original, for its key or for that of the first, whichever
   * the first has written.
   */
  @ParameterizedTest
  @EnumSource(names = {"APPROVED", "FORWARDED", "DECLINED", "NOT_THERE"})
  void twoCopiesOfAReversalAtOnce_storeOne_andBothGet00(Original state) throws Exception {
    open();
    IsoMessage request = original(state);
    IsoMessage reversal = reversalOf(request);
    pauseAfter("INSERT", "reversal", "true");
    try (Connection holder = server.connect()) {
      hold(holder);
      acquirer.send(reversal);
      awaitWaiting(1);
      acquirer.send(reversal);
      awaitWaiting(2);
      holder.rollback();
    }

    assertCode(acquirer.receive().orElseThrow(), reversal, "00");
    assertCode(acquirer.receive().orElseThrow(), reversal, "00");
    assertStoredFor(reversal, request);
    boolean needsAnAdvice = state == Original.APPROVED || state == Original.FORWARDED;
    assertThat(advices(request)).hasSize(needsAnAdvice ? 1 : 0);
    // Each copy has a thread of its own. The commit of the first lets the second go on, so the
    // second can write its line before the first does.
    List<String> lines = new ArrayList<>(List.of(line("duplicate_request", reversal)));
    if (state == Original.NOT_THERE) {
      lines.add(line("reversed_before_request", reversal));
    }
    assertThat(logs.all()).containsExactlyInAnyOrderElementsOf(lines);
  }

  @Test
  void usedKeyForAnotherOriginal_gets94_andLeavesThatOneAlone() throws Exception {
    open();
    IsoMessage request = original(Original.APPROVED);
    IsoMessage other = original(Original.APPROVED);
    IsoMessage reversal = reversalOf(request);
    acquirer.send(reversal);
    assertThat(acquirer.receive()).isPresent();
    IsoMessage reused = reversalOf(other, stanIn(reversal));

    acquirer.send(reused);

    assertCode(acquirer.receive().orElseThrow(), reused, "94");
    assertThat(row(other)).containsEntry("state", "APPROVED");
    assertThat(advices(other)).isEmpty();
    assertStoredFor(reversal, request);
    assertThat(logs.all())
        .containsExactly(line("duplicate_request", reused), line("key_reused", reused));
  }

  /**
   * The key is still free when the second looks. It has changed the state of its own original when
   * it meets the first, and all of that must be undone.
   */
  @ParameterizedTest
  @EnumSource(names = {"APPROVED", "FORWARDED", "DECLINED", "NOT_THERE"})
  void sameKeyForTwoOriginalsAtOnce_undoesOnlyTheFirst(Original state) throws Exception {
    open();
    IsoMessage request = original(Original.APPROVED);
    IsoMessage other = original(state);
    IsoMessage reversal = reversalOf(request);
    IsoMessage reused = reversalOf(other, stanIn(reversal));
    List<Map<String, String>> before = rows(other);
    List<String> history = state == Original.NOT_THERE ? List.of() : events(other);
    pauseAfter("INSERT", "reversal", "true");
    try (Connection holder = server.connect()) {
      hold(holder);
      acquirer.send(reversal);
      awaitWaiting(1);
      acquirer.send(reused);
      awaitWaiting(2);
      holder.rollback();
    }

    List<String> codes = new ArrayList<>();
    for (int i = 0; i < 2; i++) {
      codes.add(acquirer.receive().orElseThrow().get(Field.RESPONSE_CODE).orElseThrow());
    }
    assertThat(codes).containsExactlyInAnyOrder("00", "94");
    assertThat(rows(other)).isEqualTo(before);
    if (state != Original.NOT_THERE) {
      assertThat(advices(other)).isEmpty();
      assertThat(events(other)).as("nobody raced for it").isEqualTo(history);
    }
    assertThat(row(request)).containsEntry("state", "REVERSING");
    assertStoredFor(reversal, request);
    if (state == Original.FORWARDED) {
      // It is still waited for.
      change(other, "state = 'DECLINED', response_code = '05'");
    }
  }

  @ParameterizedTest
  @EnumSource(names = {"PAN", "AMOUNT", "CURRENCY"})
  void reversalThatDoesNotFitItsOriginal_gets12_andChangesNothing(Field field) throws Exception {
    open();
    IsoMessage request = original(Original.APPROVED);
    String value =
        switch (field) {
          case PAN -> TestCards.generate("999999", 16, new SplittableRandom(15)).digits();
          case AMOUNT -> "000000012344";
          default -> "978";
        };
    IsoMessage reversal = with(reversalOf(request), field, value);
    Map<String, String> before = row(request);

    acquirer.send(reversal);

    assertCode(acquirer.receive().orElseThrow(), reversal, "12");
    assertThat(row(request)).isEqualTo(before);
    assertThat(advices(request)).isEmpty();
    assertThat(stored(reversal)).isEmpty();
    assertThat(logs.all()).containsExactly(lineWithId("reversal_mismatch", reversal, request));
  }

  /** The last step of each statement fails: nothing before it may stay. */
  @ParameterizedTest
  @EnumSource(names = {"APPROVED", "FORWARDED", "DECLINED", "NOT_THERE"})
  void reversalThatCantBeStored_getsNothing_andLeavesNothing(Original state) throws Exception {
    open();
    IsoMessage request = original(state);
    IsoMessage reversal = reversalOf(request);
    List<Map<String, String>> before = rows(request);
    refuse("reversal");
    try (Logs journal = Logs.of(Journal.class)) {
      acquirer.send(reversal);
      awaitRefusal(journal, reversal);
    }

    assertAcquirerGetsNothing();
    assertThat(rows(request)).isEqualTo(before);
    if (state != Original.NOT_THERE) {
      assertThat(advices(request)).isEmpty();
    }

    // The acquirer repeats it, as it must.
    server.run("DROP TRIGGER test ON reversal");
    acquirer.send(reversal);
    assertCode(acquirer.receive().orElseThrow(), reversal, "00");
    assertStoredFor(reversal, request);
  }

  @Test
  void adviceThatCantBeQueued_leavesTheApproval_andTheAcquirerGetsNothing() throws Exception {
    open();
    IsoMessage request = original(Original.APPROVED);
    IsoMessage reversal = reversalOf(request);
    refuse("saf");

    try (Logs journal = Logs.of(Journal.class)) {
      acquirer.send(reversal);
      awaitRefusal(journal, reversal);
    }

    assertAcquirerGetsNothing();
    assertThat(row(request)).containsEntry("state", "APPROVED");
    assertThat(stored(reversal)).isEmpty();
  }

  /** The statement failed in the trigger of {@link #refuse}, and nowhere else. */
  private static void awaitRefusal(Logs journal, IsoMessage reversal) {
    Await.until("the failure", () -> !journal.all().isEmpty());
    assertThat(journal.all())
        .singleElement()
        .asString()
        .startsWith("event=journal_failed step=")
        .endsWith(" stan=" + stanIn(reversal) + " sqlstate=P0001 error=PSQLException");
  }

  @Test
  void whenTheReversalCantBeLookedUp_nothingIsSent() throws Exception {
    open();
    IsoMessage request = original(Original.APPROVED);
    IsoMessage reversal = reversalOf(request);

    assertNothingIsSentWithout(
        "ALTER TABLE reversal RENAME TO hidden",
        "ALTER TABLE hidden RENAME TO reversal",
        request,
        reversal,
        "step=find_reversal stan=" + stanIn(reversal) + " sqlstate=42P01");
  }

  /** Only the look at the original reads this column. */
  @Test
  void whenTheOriginalCantBeLookedUp_nothingIsSent() throws Exception {
    open();
    IsoMessage request = original(Original.APPROVED);
    IsoMessage reversal = reversalOf(request);

    assertNothingIsSentWithout(
        "ALTER TABLE journal RENAME COLUMN response_code TO hidden",
        "ALTER TABLE journal RENAME COLUMN hidden TO response_code",
        request,
        reversal,
        "step=find stan=" + stanIn(request) + " sqlstate=42703");
  }

  private void assertNothingIsSentWithout(
      String hide, String showAgain, IsoMessage request, IsoMessage reversal, String failure)
      throws Exception {
    server.run(hide);
    try (Logs journal = Logs.of(Journal.class)) {
      acquirer.send(reversal);
      Await.until("the failure", () -> !journal.all().isEmpty());
      // To the end, or a step that should not follow would not be in the log yet.
      awaitWorkDone();
      assertThat(journal.all())
          .containsExactly("event=journal_failed " + failure + " error=PSQLException");
    } finally {
      server.run(showAgain);
    }

    assertAcquirerGetsNothing();
    assertThat(row(request)).containsEntry("state", "APPROVED");
    assertThat(stored(reversal)).isEmpty();
  }

  /**
   * Its update finds the row and changes nothing, every time, as if somebody were always faster.
   */
  @Test
  void raceThatIsLostAgainAndAgain_isGivenUpAfterFiveRounds() throws Exception {
    open();
    IsoMessage request = original(Original.APPROVED);
    IsoMessage reversal = reversalOf(request);
    server.run("CREATE TRIGGER test BEFORE UPDATE ON journal FOR EACH ROW EXECUTE FUNCTION skip()");

    acquirer.send(reversal);
    Await.until("the end", () -> !logs.all().isEmpty());

    assertThat(logs.all()).containsExactly(line("reversal_given_up", reversal) + " rounds=5");
    assertAcquirerGetsNothing();
    assertThat(events(request)).filteredOn(event -> event.startsWith("lost_race")).hasSize(5);
    assertThat(advices(request)).isEmpty();
    assertThat(stored(reversal)).isEmpty();
  }

  @Test
  void whenTheTimeIsOver_noFurtherRoundIsStarted() throws Exception {
    timeForRounds = Duration.ofNanos(1);
    open();
    IsoMessage request = original(Original.APPROVED);
    IsoMessage reversal = reversalOf(request);
    server.run("CREATE TRIGGER test BEFORE UPDATE ON journal FOR EACH ROW EXECUTE FUNCTION skip()");

    acquirer.send(reversal);
    Await.until("the end", () -> !logs.all().isEmpty());

    assertThat(logs.all()).containsExactly(line("reversal_given_up", reversal) + " rounds=1");
    assertAcquirerGetsNothing();
  }

  /** The hash of the same card is another one then, so nobody can say whether it fits. */
  @Test
  void originalMadeWithOtherCardKeys_isLeftAlone_andNothingIsSent() throws Exception {
    open();
    IsoMessage request = original(Original.APPROVED);
    IsoMessage reversal = reversalOf(request);
    change(request, "pan_key_version = 2");

    acquirer.send(reversal);
    Await.until("the line", () -> !logs.all().isEmpty());

    assertThat(logs.all()).containsExactly(lineWithId("card_key_changed", reversal, request));
    assertAcquirerGetsNothing();
    assertThat(row(request)).containsEntry("state", "APPROVED");
    assertThat(stored(reversal)).isEmpty();
  }

  /** Field 90 always has 11 digits, field 32 need not. */
  @Test
  void acquirerIdOfAnyLength_findsItsRequest() throws Exception {
    open();
    IsoMessage request = with(newRequest(), Field.ACQUIRER_ID, "777");
    acquirer.send(request);
    atIssuer.send(answerTo(atIssuer.receive().orElseThrow()));
    assertThat(acquirer.receive()).isPresent();
    IsoMessage reversal = reversalOf(request);

    acquirer.send(reversal);

    assertCode(acquirer.receive().orElseThrow(), reversal, "00");
    assertThat(row(request)).containsEntry("state", "REVERSING");
  }

  @Test
  void reversalInHandAtShutdown_getsNothing() throws Exception {
    open();
    IsoMessage request = original(Original.APPROVED);
    IsoMessage reversal = reversalOf(request);
    pauseAfter("INSERT", "reversal", "true");
    try (Connection holder = server.connect()) {
      hold(holder);
      acquirer.send(reversal);
      awaitWaiting(1);
      assertThat(row(request)).as("not committed yet").containsEntry("state", "APPROVED");
      assertThat(stored(reversal)).as("not committed yet").isEmpty();

      listener.close();

      assertThat(acquirer.receive()).as("the end of the stream").isEmpty();
      assertThat(listener.isTerminated()).isTrue();
    }
  }
}
