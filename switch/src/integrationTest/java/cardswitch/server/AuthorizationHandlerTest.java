package cardswitch.server;

import static cardswitch.server.Authorizations.answerTo;
import static cardswitch.server.Authorizations.refusal;
import static cardswitch.server.Authorizations.with;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.SampleMessages;
import cardswitch.iso.Wire;
import cardswitch.iso.card.TestCards;
import cardswitch.server.InFlight.Place;
import cardswitch.server.card.TestKeys;
import cardswitch.server.journal.Database;
import cardswitch.server.journal.Journal;
import cardswitch.server.journal.TestDatabase;
import java.io.IOException;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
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
 * Steps 4 to 9 of docs/design.md section 27, and sections 30 and 33, with a real acquirer
 * connection, a real database and an issuer that does what the test says. Each test has a request
 * of its own.
 */
@Timeout(60)
class AuthorizationHandlerTest {

  /** Longer than any test runs: a wait that ends was ended by something else. */
  private static final Duration LONG = Duration.ofMinutes(5);

  private static final Instant NOW = Instant.parse("2026-12-24T10:00:00.750Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  /** How long a test looks for a message that must not come. A correct switch can't fail it. */
  private static final Duration QUIET = Duration.ofMillis(200);

  /** In flight at the issuer. */
  private static final int PLACES = 2;

  private static final AtomicInteger STAN = new AtomicInteger();

  private static TestDatabase server;
  private static Database database;

  // Two counters, because the link and the acquirer connect at the same time: the acquirer is 2.
  private final AtomicLong linkIds = new AtomicLong(100);
  private final AtomicLong connectionIds = new AtomicLong(1);
  private final Logs logs = Logs.of(AuthorizationHandler.class);
  private final RequestsInHand inHand = new RequestsInHand(LONG);
  private volatile Optional<String> route = Optional.of("BANK_A");
  private ScriptedIssuer issuer;
  private IssuerLinks links;
  private AcquirerListener listener;
  private Peer acquirer;
  private Peer atIssuer;

  @BeforeAll
  static void openDatabase() throws Exception {
    server = TestDatabase.create();
    // Long limits: some tests hold a lock until they have seen that nothing was sent.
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
    // What a test calls when a step has to fail in the database itself.
    server.run(
        "CREATE FUNCTION refuse() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$");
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
    if (atIssuer != null) {
      atIssuer.close();
    }
    listener.close();
    assertThat(listener.isTerminated()).as("no thread of the port is left").isTrue();
    int free = links.get("BANK_A").orElseThrow().freePlaces();
    links.close();
    issuer.close();
    server.run("DROP TRIGGER IF EXISTS refuse ON journal");
    server.run("DROP TRIGGER IF EXISTS refuse ON saf");
    assertThat(free).as("free places at the end").isEqualTo(PLACES);
  }

  /** Opens the acquirer port and the link, and waits until both are up. */
  private void open(Duration answerTimeout) throws IOException {
    open(answerTimeout, TestLinks.quick());
  }

  private void open(Duration answerTimeout, IssuerLinkConfig.Builder linkConfig)
      throws IOException {
    openWithoutLink(answerTimeout, linkConfig);
    atIssuer = issuer.acceptUp();
    awaitLink();
  }

  private void openWithoutLink(Duration answerTimeout) throws IOException {
    openWithoutLink(answerTimeout, TestLinks.quick());
  }

  private void openWithoutLink(Duration answerTimeout, IssuerLinkConfig.Builder linkConfig)
      throws IOException {
    IssuerLinkConfig config = linkConfig.maxInFlight(PLACES).build();
    links =
        IssuerLinks.open(
            List.of(issuer.address("BANK_A")), config, CLOCK, linkIds::incrementAndGet);
    AuthorizationHandler handler =
        new AuthorizationHandler(
            card -> route,
            id -> links.get(id).flatMap(IssuerLink::tryAcquire),
            new Journal(database, CLOCK, answerTimeout),
            TestKeys.vault(),
            inHand,
            CLOCK,
            answerTimeout);
    listener =
        AcquirerListener.open(
            SwitchConfig.builder().port(0).drainTimeout(Duration.ofMillis(500)).build(),
            new AcquirerHandler(CLOCK, handler, (conn, request, reversal) -> Optional.empty()),
            connectionIds::incrementAndGet,
            socket -> {});
    acquirer = Peer.connect(listener.port());
  }

  private void awaitLink() {
    Await.until(
        "the link to be up",
        () -> {
          Optional<Place> place = links.get("BANK_A").orElseThrow().tryAcquire();
          place.ifPresent(Place::close);
          return place.isPresent();
        });
  }

  /** The sample request with a trace number of its own. */
  private static IsoMessage newRequest() {
    return Authorizations.request(STAN.incrementAndGet());
  }

  private static List<Map<String, String>> rows(IsoMessage request) {
    return server.rows(
        "SELECT * FROM journal WHERE stan = '" + request.get(Field.STAN).orElseThrow() + "'");
  }

  private static Map<String, String> row(IsoMessage request) {
    List<Map<String, String>> rows = rows(request);
    assertThat(rows).as("rows of the request").hasSize(1);
    return rows.getFirst();
  }

  /** What happened to the row, as {@code event} or {@code event:from>to}. */
  private static List<String> events(IsoMessage request) {
    return server
        .rows(
            "SELECT concat(event, ':' || coalesce(from_state, 'new') || '>' || to_state) AS what"
                + " FROM journal_event WHERE journal_id = "
                + row(request).get("id")
                + " ORDER BY id")
        .stream()
        .map(event -> event.get("what"))
        .toList();
  }

  private static List<Map<String, String>> advices(IsoMessage request) {
    return server.rows("SELECT * FROM saf WHERE journal_id = " + row(request).get("id"));
  }

  /**
   * The acquirer gets a 68. Read over another connection right after it, the state and the advice
   * are already there.
   */
  private void assertTimedOut(IsoMessage request, String reason) throws IOException {
    IsoMessage answer = acquirer.receive().orElseThrow();
    Map<String, String> row = row(request);
    List<Map<String, String>> advices = advices(request);

    assertEcho(answer, request);
    assertThat(answer.responseCode()).contains(ResponseCode.RESPONSE_RECEIVED_LATE);
    assertThat(answer.has(Field.AUTHORIZATION_CODE)).isFalse();
    assertThat(row).containsEntry("state", "TIMED_OUT").containsEntry("response_code", "68");
    assertThat(advices)
        .singleElement()
        .satisfies(advice ->
            assertThat(advice)
                .containsEntry("state", "PENDING")
                .containsEntry("reason", reason)
                .containsEntry("issuer_id", "BANK_A"));
    assertThat(events(request))
        .containsExactly("received:new>FORWARDED", "state_changed:FORWARDED>TIMED_OUT");
  }

  private String logLine(String event, IsoMessage request) {
    return "event="
        + event
        + " conn=2 mti=0100 stan="
        + stanIn(request)
        + " id="
        + row(request).get("id");
  }

  private static void assertEcho(IsoMessage answer, IsoMessage request) {
    assertThat(answer.mti()).isEqualTo(Mti.AUTHORIZATION_RESPONSE);
    for (Field field : Mti.AUTHORIZATION_RESPONSE.echoedFields()) {
      assertThat(answer.get(field)).as("field " + field.number()).isEqualTo(request.get(field));
    }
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

  @Test
  void approval_reachesTheAcquirer_withItsOwnFields() throws Exception {
    open(LONG);
    // Shorter than the 11 digits that the journal and the issuer get.
    IsoMessage request = with(newRequest(), Field.ACQUIRER_ID, "654321");

    acquirer.send(request);
    IsoMessage atTheIssuer = atIssuer.receive().orElseThrow();
    atIssuer.send(with(answerTo(atTheIssuer), Field.AUTHORIZATION_CODE, "ZX81QL"));
    IsoMessage answer = acquirer.receive().orElseThrow();

    assertEcho(answer, request);
    assertThat(answer.responseCode()).contains(ResponseCode.APPROVED);
    assertThat(answer.get(Field.AUTHORIZATION_CODE)).contains("ZX81QL");
    assertThat(row(request))
        .containsEntry("state", "APPROVED")
        .containsEntry("response_code", "00")
        .containsEntry("auth_code", "ZX81QL")
        .containsEntry("issuer_id", "BANK_A")
        .containsEntry("transmitted_at", "2026-12-23 09:38:17+00")
        .containsEntry("pan_masked", SampleMessages.card().masked());
    assertThat(events(request))
        .containsExactly("received:new>FORWARDED", "state_changed:FORWARDED>APPROVED");
  }

  @Test
  void requestToTheIssuer_hasTheAcquirersFields_butTheSwitchsOwnTraceNumberAndTime()
      throws Exception {
    open(LONG);
    IsoMessage request = with(newRequest(), Field.ACQUIRER_ID, "654321");

    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    atIssuer.send(answerTo(sent));
    assertThat(acquirer.receive()).isPresent();

    SortedMap<Integer, String> expected = Wire.fields(request);
    expected.put(7, "1224100000");
    expected.put(11, row(request).get("issuer_stan"));
    expected.put(32, "00000654321");
    // A boolean, so that a failure can't print the card number.
    assertThat(Wire.fields(sent).equals(expected)).as("the fields are as expected").isTrue();
    assertThat(row(request))
        .containsEntry("issuer_transmitted_at", "2026-12-24 10:00:00+00")
        .containsEntry("acquirer_id", "00000654321");
  }

  @ParameterizedTest
  @ValueSource(strings = {"05", "14", "30", "51", "61", "91", "96"})
  void anyOtherCodeOfTheIssuer_isADecline_andIsPassedOn(String code) throws Exception {
    open(LONG);
    IsoMessage request = newRequest();

    acquirer.send(request);
    atIssuer.send(refusal(answerTo(atIssuer.receive().orElseThrow()), code));
    IsoMessage answer = acquirer.receive().orElseThrow();

    assertEcho(answer, request);
    assertThat(answer.get(Field.RESPONSE_CODE)).contains(code);
    assertThat(answer.has(Field.AUTHORIZATION_CODE)).isFalse();
    assertThat(row(request))
        .containsEntry("state", "DECLINED")
        .containsEntry("response_code", code);
  }

  private void assertRefusedByTheSwitch(IsoMessage request, String code, String issuerId)
      throws IOException {
    acquirer.send(request);
    IsoMessage answer = acquirer.receive().orElseThrow();

    assertEcho(answer, request);
    assertThat(answer.get(Field.RESPONSE_CODE)).contains(code);
    assertThat(row(request))
        .containsEntry("state", "REFUSED")
        .containsEntry("response_code", code)
        .containsEntry("issuer_id", issuerId)
        .containsEntry("issuer_stan", null);
    assertThat(events(request)).containsExactly("received:new>REFUSED");
  }

  private static String stanIn(IsoMessage request) {
    return request.get(Field.STAN).orElseThrow();
  }

  @Test
  void cardThatFailsTheLuhnCheck_gets14_andIsNotRouted() throws Exception {
    open(LONG);
    IsoMessage valid = newRequest();
    String digits = valid.pan().orElseThrow().digits();
    int last = digits.charAt(digits.length() - 1) - '0';
    SortedMap<Integer, String> fields = Wire.fields(valid);
    fields.put(2, digits.substring(0, digits.length() - 1) + (last + 1) % 10);
    IsoMessage request = Authorizations.decode(Mti.AUTHORIZATION_REQUEST, fields);

    assertRefusedByTheSwitch(request, "14", null);

    assertIssuerGotNothing();
    assertThat(logs.all())
        .containsExactly("event=invalid_card_number conn=2 mti=0100 stan=" + stanIn(request));
  }

  @Test
  void cardWithoutARoute_gets91() throws Exception {
    open(LONG);
    route = Optional.empty();
    IsoMessage request = newRequest();

    assertRefusedByTheSwitch(request, "91", null);

    assertIssuerGotNothing();
    assertThat(logs.all())
        .containsExactly("event=no_route conn=2 mti=0100 stan=" + stanIn(request));
  }

  @Test
  void linkThatIsDown_gives91() throws Exception {
    issuer.close();
    openWithoutLink(LONG);

    assertRefusedByTheSwitch(newRequest(), "91", "BANK_A");
  }

  /** An open connection is not enough. One answered echo is, and then the next request goes out. */
  @Test
  void issuerThatHasAnsweredNoEcho_gives91_withoutAnAdvice() throws Exception {
    openWithoutLink(LONG);
    atIssuer = issuer.accept();
    IsoMessage echo = atIssuer.receive().orElseThrow();
    IsoMessage refused = newRequest();

    assertRefusedByTheSwitch(refused, "91", "BANK_A");
    assertThat(advices(refused)).isEmpty();
    assertIssuerGotNothing();

    atIssuer.send(answerTo(echo));
    awaitLink();
    acquirer.send(refused);
    assertThat(acquirer.receive().orElseThrow().responseCode())
        .as("a copy of the refused request")
        .contains(ResponseCode.ISSUER_UNAVAILABLE);
    IsoMessage next = newRequest();
    acquirer.send(next);
    approve(atIssuer.receive().orElseThrow());
    assertThat(acquirer.receive().orElseThrow().responseCode()).contains(ResponseCode.APPROVED);
    assertThat(row(next)).containsEntry("state", "APPROVED");
  }

  /** What may have left is reversed; what comes after that never leaves. */
  @Test
  void issuerThatGoesSilent_gives68ToWhatIsInFlight_andThen91() throws Exception {
    // Long enough for a slow insert before the first echo.
    open(LONG, TestLinks.quick().echoAfter(Duration.ofSeconds(3)).echoWait(Duration.ofMillis(300)));
    IsoMessage request = newRequest();
    acquirer.send(request);
    IsoMessage received = atIssuer.receive().orElseThrow();
    while (received.mti() == Mti.NETWORK_REQUEST) {
      received = atIssuer.receive().orElseThrow();
    }

    // The wait for its answer would last for minutes, so only the end of the link can end it.
    assertTimedOut(request, "link_lost");

    IsoMessage next = newRequest();
    assertRefusedByTheSwitch(next, "91", "BANK_A");
    assertThat(advices(next)).isEmpty();
  }

  /** A route to an issuer that was added after the start. */
  @Test
  void issuerWithoutALink_gives91() throws Exception {
    open(LONG);
    route = Optional.of("BANK_B");
    IsoMessage request = newRequest();

    assertRefusedByTheSwitch(request, "91", "BANK_B");

    assertThat(logs.all())
        .containsExactly(
            "event=issuer_unavailable conn=2 mti=0100 stan=" + stanIn(request) + " issuer=BANK_B");
  }

  @Test
  void withEveryPlaceTaken_theNextGets91_andTheOthersTheirAnswers() throws Exception {
    open(LONG);
    IsoMessage first = newRequest();
    IsoMessage second = newRequest();
    acquirer.send(first, second);
    List<IsoMessage> waiting = new ArrayList<>();
    waiting.add(atIssuer.receive().orElseThrow());
    waiting.add(atIssuer.receive().orElseThrow());

    assertRefusedByTheSwitch(newRequest(), "91", "BANK_A");
    assertIssuerGotNothing();

    waiting.forEach(this::approve);
    assertThat(acquirer.receiveStans(2)).containsExactlyInAnyOrder(stanIn(first), stanIn(second));
  }

  private void approve(IsoMessage request) {
    try {
      atIssuer.send(answerTo(request));
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  /** Rule 1, for both messages: read over another connection, the row is already there. */
  @Test
  void rowIsCommitted_beforeTheMessageThatReflectsIt() throws Exception {
    open(LONG);
    for (int i = 0; i < 20; i++) {
      IsoMessage request = newRequest();
      acquirer.send(request);

      IsoMessage sent = atIssuer.receive().orElseThrow();
      assertThat(row(request))
          .as("when the issuer has the 0100")
          .containsEntry("state", "FORWARDED");
      atIssuer.send(answerTo(sent));
      assertThat(acquirer.receive()).isPresent();
      assertThat(row(request))
          .as("when the acquirer has the 0110")
          .containsEntry("state", "APPROVED");
    }
  }

  /** The same with the commit held back: nothing may overtake it. */
  @Test
  void whileTheInsertWaits_theIssuerGetsNothing() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    try (Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "LOCK TABLE journal IN EXCLUSIVE MODE");
      acquirer.send(request);
      Await.until("the insert to wait", () -> server.waitingForALock() == 1);

      assertIssuerGotNothing();

      holder.rollback();
    }
    approve(atIssuer.receive().orElseThrow());
    assertThat(acquirer.receive()).isPresent();
  }

  @Test
  void whileTheUpdateWaits_theAcquirerGetsNothing() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    try (Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      TestDatabase.run(
          holder, "SELECT id FROM journal WHERE stan = '" + stanIn(request) + "' FOR UPDATE");
      atIssuer.send(answerTo(sent));
      Await.until("the update to wait", () -> server.waitingForALock() == 1);

      assertAcquirerGetsNothing();

      holder.rollback();
    }
    assertThat(acquirer.receive()).isPresent();
  }

  private static void refuse(String operation) throws Exception {
    server.run(
        "CREATE TRIGGER refuse BEFORE "
            + operation
            + " ON journal FOR EACH ROW EXECUTE FUNCTION refuse()");
  }

  @Test
  void insertThatFails_sendsNothingToAnyone() throws Exception {
    open(LONG);
    refuse("INSERT");
    IsoMessage request = newRequest();
    try (Logs journal = Logs.of(Journal.class)) {
      acquirer.send(request);
      Await.until("the failure", () -> !journal.all().isEmpty());
    }

    assertAcquirerGetsNothing();
    assertIssuerGotNothing();
    assertThat(rows(request)).isEmpty();
  }

  /** Also for an answer that the switch would give by itself. */
  @Test
  void insertOfARefusalThatFails_sendsNothing() throws Exception {
    open(LONG);
    route = Optional.empty();
    refuse("INSERT");
    IsoMessage request = newRequest();
    try (Logs journal = Logs.of(Journal.class)) {
      acquirer.send(request);
      Await.until("the failure", () -> !journal.all().isEmpty());
    }

    assertAcquirerGetsNothing();
    assertThat(rows(request)).isEmpty();
  }

  @Test
  void updateThatFails_sendsNothingToTheAcquirer() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    refuse("UPDATE");
    try (Logs journal = Logs.of(Journal.class)) {
      atIssuer.send(answerTo(sent));
      Await.until("the failure", () -> !journal.all().isEmpty());
    }

    assertAcquirerGetsNothing();
    assertThat(row(request)).containsEntry("state", "FORWARDED");
  }

  /** Somebody else has decided the row while the issuer was thinking. */
  @Test
  void updateThatLosesTheRace_sendsNothingToTheAcquirer() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    server.run(
        "UPDATE journal SET state = 'DECLINED', response_code = '05' WHERE stan = '"
            + stanIn(request)
            + "'");

    atIssuer.send(answerTo(sent));
    awaitWorkDone();

    assertAcquirerGetsNothing();
    assertThat(row(request))
        .containsEntry("state", "DECLINED")
        .containsEntry("response_code", "05");
    assertThat(events(request)).containsExactly("received:new>FORWARDED", "lost_race");
  }

  @Test
  void issuerThatDoesNotAnswer_gives68_andALateAnswerChangesNothing() throws Exception {
    open(Duration.ofMillis(200));
    IsoMessage request = newRequest();
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();

    assertTimedOut(request, "timeout");
    assertThat(logs.all()).containsExactly(logLine("issuer_timeout", request));
    Map<String, String> before = row(request);

    try (Logs late = Logs.of(IssuerHandler.class)) {
      atIssuer.send(answerTo(sent));
      Await.until("the late answer to be dropped", () -> !late.all().isEmpty());
      assertThat(late.all()).allMatch(line -> line.startsWith("event=unmatched_response "));
    }

    assertAcquirerGetsNothing();
    assertThat(row(request)).isEqualTo(before);
    assertThat(events(request)).hasSize(2);
    assertThat(advices(request)).hasSize(1);
  }

  @Test
  void linkThatBreaksAfterTheSend_gives68() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    assertThat(atIssuer.receive()).isPresent();

    atIssuer.hangUp();

    assertTimedOut(request, "link_lost");
    assertThat(logs.all()).containsExactly(logLine("issuer_link_lost", request));
  }

  /** Neither says whether the issuer has taken the money. */
  @ParameterizedTest
  @ValueSource(strings = {"68", "94"})
  void codeThatSaysNothingAboutTheRequest_gives68(String code) throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);

    atIssuer.send(refusal(answerTo(atIssuer.receive().orElseThrow()), code));

    assertTimedOut(request, "unusable_answer");
    assertThat(logs.all()).containsExactly(logLine("unusable_answer", request) + " rc=" + code);
  }

  /** The 68 promises a reversal. Without the advice in the database, it is not said. */
  @Test
  void adviceThatCantBeQueued_sendsNothing_andLeavesTheRowForwarded() throws Exception {
    open(Duration.ofMillis(200));
    server.run("CREATE TRIGGER refuse BEFORE INSERT ON saf FOR EACH ROW EXECUTE FUNCTION refuse()");
    IsoMessage request = newRequest();
    try (Logs journal = Logs.of(Journal.class)) {
      acquirer.send(request);
      Await.until("the failure", () -> !journal.all().isEmpty());
    }

    assertAcquirerGetsNothing();
    assertThat(row(request)).containsEntry("state", "FORWARDED");
    assertThat(advices(request)).isEmpty();
  }

  @Test
  void whileTheTimeOutWaitsForItsCommit_theAcquirerGetsNothing() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    assertThat(atIssuer.receive()).isPresent();
    try (Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      // The statement needs this table too, so it can't commit before the lock is gone.
      TestDatabase.run(holder, "LOCK TABLE saf IN EXCLUSIVE MODE");
      atIssuer.hangUp();
      Await.until("the statement to wait", () -> server.waitingForALock() == 1);

      assertAcquirerGetsNothing();

      holder.rollback();
    }
    assertTimedOut(request, "link_lost");
  }

  /** Somebody else has decided the row while the issuer was silent. */
  @Test
  void timeOutThatLosesTheRace_sendsNothing_andQueuesNothing() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    assertThat(atIssuer.receive()).isPresent();
    server.run(
        "UPDATE journal SET state = 'DECLINED', response_code = '05' WHERE stan = '"
            + stanIn(request)
            + "'");

    atIssuer.hangUp();
    awaitWorkDone();

    assertAcquirerGetsNothing();
    assertThat(row(request)).containsEntry("state", "DECLINED");
    assertThat(advices(request)).isEmpty();
    assertThat(events(request)).containsExactly("received:new>FORWARDED", "lost_race");
  }

  /** The link ends between the insert and the send: certain that the issuer has nothing. */
  @Test
  void linkThatBreaksBeforeTheSend_gives91() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    try (Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "LOCK TABLE journal IN EXCLUSIVE MODE");
      acquirer.send(request);
      Await.until("the insert to wait", () -> server.waitingForALock() == 1);
      try (Logs link = Logs.of(IssuerLink.class)) {
        atIssuer.hangUp();
        // The new connection shows that the old one, on which the place was taken, has ended.
        atIssuer = issuer.acceptUp();
        Await.until(
            "the link to be up", () -> !link.lines(Level.INFO, "event=issuer_up ").isEmpty());
      }
      holder.rollback();
    }

    IsoMessage answer = acquirer.receive().orElseThrow();
    assertEcho(answer, request);
    assertThat(answer.responseCode()).contains(ResponseCode.ISSUER_UNAVAILABLE);
    assertIssuerGotNothing();
    assertThat(row(request)).containsEntry("state", "REFUSED").containsEntry("response_code", "91");
    assertThat(events(request))
        .containsExactly("received:new>FORWARDED", "state_changed:FORWARDED>REFUSED");
  }

  /** The sequence comes round while the first request with that number still waits. */
  @Test
  void traceNumberStillInUse_gives96_andTheFirstKeepsWaiting() throws Exception {
    open(LONG);
    IsoMessage first = newRequest();
    acquirer.send(first);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    int number = Integer.parseInt(sent.get(Field.STAN).orElseThrow());
    // The journal has a key on issuer, number and time, and the clock of this test stands still.
    server.run(
        "UPDATE journal SET issuer_transmitted_at = issuer_transmitted_at - interval '1 day' WHERE stan = '"
            + stanIn(first)
            + "'");
    server.run("SELECT setval('issuer_stan_seq', " + number + ", false)");
    IsoMessage second = newRequest();

    acquirer.send(second);

    IsoMessage answer = acquirer.receive().orElseThrow();
    assertEcho(answer, second);
    assertThat(answer.responseCode()).contains(ResponseCode.SYSTEM_ERROR);
    assertThat(row(second)).containsEntry("state", "REFUSED").containsEntry("response_code", "96");
    assertIssuerGotNothing();
    approve(sent);
    assertThat(acquirer.receiveStans(1)).containsExactly(stanIn(first));
  }

  private String duplicateLine(int connection, IsoMessage request) {
    return "event=duplicate_request conn=" + connection + " mti=0100 stan=" + stanIn(request);
  }

  private String reusedLine(int connection, IsoMessage request) {
    return "event=key_reused conn=" + connection + " mti=0100 stan=" + stanIn(request);
  }

  /** Once it is in the log, the copy has found the first at work and will not go further. */
  private void awaitCopies(int count) {
    Await.until(
        "the copies to be noticed",
        () -> logs.lines(Level.WARNING, "event=duplicate_request ").size() == count);
  }

  /** Until the switch knows that a peer is gone. */
  private void awaitAConnectionToClose() {
    Await.until(
        "the switch to see the close",
        () -> listener.connections().stream().anyMatch(c -> c.closeReason().isPresent()));
  }

  private static void assertApproved(IsoMessage answer, IsoMessage request, String authCode) {
    assertEcho(answer, request);
    assertThat(answer.responseCode()).contains(ResponseCode.APPROVED);
    assertThat(answer.get(Field.AUTHORIZATION_CODE)).contains(authCode);
  }

  private static void assertCode(IsoMessage answer, IsoMessage request, String code) {
    assertEcho(answer, request);
    assertThat(answer.get(Field.RESPONSE_CODE)).contains(code);
    assertThat(answer.has(Field.AUTHORIZATION_CODE)).isFalse();
  }

  /** Sends the request, and leaves its row FORWARDED with nobody working on it. */
  private void leaveForwarded(IsoMessage request) throws Exception {
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    refuse("UPDATE");
    try (Logs journal = Logs.of(Journal.class)) {
      atIssuer.send(answerTo(sent));
      Await.until("the failure", () -> !journal.all().isEmpty());
    }
    awaitWorkDone();
    server.run("DROP TRIGGER refuse ON journal");
    assertThat(row(request)).containsEntry("state", "FORWARDED");
    assertThat(inHand.size()).as("requests in hand").isZero();
  }

  /** Each differs from the first in one of the fields that make it the same purchase. */
  private static IsoMessage withOtherContent(IsoMessage request, Field field) {
    return switch (field) {
      case PAN ->
          with(request, field, TestCards.generate("999999", 16, new SplittableRandom(14)).digits());
      case AMOUNT -> with(request, field, "000000000777");
      case CURRENCY -> with(request, field, "978");
      case PROCESSING_CODE -> with(request, field, "010000");
      default -> throw new IllegalArgumentException("not compared: " + field);
    };
  }

  @Test
  void copyInFlight_getsTheAnswerOfTheFirst_andTheIssuerOneRequest() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request, request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    awaitCopies(1);
    assertAcquirerGetsNothing();

    atIssuer.send(with(answerTo(sent), Field.AUTHORIZATION_CODE, "ZX81QL"));

    assertApproved(acquirer.receive().orElseThrow(), request, "ZX81QL");
    assertApproved(acquirer.receive().orElseThrow(), request, "ZX81QL");
    assertIssuerGotNothing();
    assertThat(logs.all()).containsExactly(duplicateLine(2, request));
    assertThat(events(request))
        .containsExactly("received:new>FORWARDED", "state_changed:FORWARDED>APPROVED");
  }

  /** The usual reason for a copy: the acquirer has lost its connection. */
  @Test
  void copyOnAnotherConnection_getsItsAnswer_whenTheFirstConnectionIsGone() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    try (Peer second = Peer.connect(listener.port())) {
      second.send(request);
      awaitCopies(1);
      acquirer.hangUp();
      awaitAConnectionToClose();
      approve(sent);

      assertApproved(second.receive().orElseThrow(), request, authCodeOf(sent));
    }
    assertIssuerGotNothing();
    assertThat(row(request)).containsEntry("state", "APPROVED");
  }

  @Test
  void firstGetsItsAnswer_whenTheConnectionOfTheCopyIsGone() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    try (Peer second = Peer.connect(listener.port())) {
      second.send(request);
      awaitCopies(1);
    }
    awaitAConnectionToClose();
    approve(sent);

    assertApproved(acquirer.receive().orElseThrow(), request, authCodeOf(sent));
    assertIssuerGotNothing();
  }

  private static String authCodeOf(IsoMessage sent) {
    return answerTo(sent).get(Field.AUTHORIZATION_CODE).orElseThrow();
  }

  /** The key is entered before the first database call, so only the first gets to the insert. */
  @Test
  void sameRequestTwiceAtTheSameTime_reachesTheIssuerOnce_andBothAreAnswered() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    try (Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "LOCK TABLE journal IN EXCLUSIVE MODE");
      acquirer.send(request, request);
      awaitCopies(1);
      Await.until("the insert to wait", () -> server.waitingForALock() == 1);
      holder.rollback();
    }

    approve(atIssuer.receive().orElseThrow());

    assertThat(acquirer.receiveStans(2)).containsExactly(stanIn(request), stanIn(request));
    assertIssuerGotNothing();
    assertAcquirerGetsNothing();
    assertThat(row(request)).containsEntry("state", "APPROVED");
    assertThat(logs.all()).containsExactly(duplicateLine(2, request));
  }

  /** Rule 1 holds for the copy too. */
  @Test
  void whileTheUpdateWaits_theCopyGetsNothing() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    try (Peer second = Peer.connect(listener.port());
        Connection holder = server.connect()) {
      second.send(request);
      awaitCopies(1);
      holder.setAutoCommit(false);
      TestDatabase.run(
          holder, "SELECT id FROM journal WHERE stan = '" + stanIn(request) + "' FOR UPDATE");
      approve(sent);
      Await.until("the update to wait", () -> server.waitingForALock() == 1);

      second.assertNothingArrivesFor(QUIET);

      holder.rollback();
      assertApproved(second.receive().orElseThrow(), request, authCodeOf(sent));
    }
    assertThat(acquirer.receive()).isPresent();
  }

  @Test
  void commitThatFails_givesNothingToTheCopyEither() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request, request, withOtherContent(request, Field.AMOUNT));
    IsoMessage sent = atIssuer.receive().orElseThrow();
    awaitCopies(2);
    refuse("UPDATE");
    approve(sent);
    awaitWorkDone();

    assertAcquirerGetsNothing();
    assertThat(row(request)).containsEntry("state", "FORWARDED");
    assertThat(inHand.size()).as("requests in hand").isZero();
  }

  @Test
  void raceThatTheFirstLoses_givesNothingToTheCopyEither() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request, request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    awaitCopies(1);
    server.run(
        "UPDATE journal SET state = 'DECLINED', response_code = '05' WHERE stan = '"
            + stanIn(request)
            + "'");
    approve(sent);
    awaitWorkDone();

    assertAcquirerGetsNothing();
    // The next one finds the row at its end.
    acquirer.send(request);
    assertCode(acquirer.receive().orElseThrow(), request, "05");
  }

  @Test
  void copyInFlight_ofARequestThatTimesOut_gets68_andThereIsOneAdvice() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request, request);
    assertThat(atIssuer.receive()).isPresent();
    awaitCopies(1);

    atIssuer.hangUp();

    assertCode(acquirer.receive().orElseThrow(), request, "68");
    assertCode(acquirer.receive().orElseThrow(), request, "68");
    assertThat(advices(request)).hasSize(1);
  }

  /** Nothing of the row changes, whatever the state. */
  private void assertCopyAfterTheEnd_gets(IsoMessage request, String code) throws IOException {
    Map<String, String> before = row(request);
    List<String> events = events(request);

    acquirer.send(request);
    IsoMessage answer = acquirer.receive().orElseThrow();

    assertCode(answer, request, code);
    assertIssuerGotNothing();
    assertThat(row(request)).isEqualTo(before);
    assertThat(events(request)).isEqualTo(events);
    assertThat(logs.all()).endsWith(duplicateLine(2, request));
  }

  @Test
  void copyOfAnApprovedRequest_getsTheSameAnswer_withTheAuthorizationCode() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    atIssuer.send(with(answerTo(sent), Field.AUTHORIZATION_CODE, "ZX81QL"));
    IsoMessage first = acquirer.receive().orElseThrow();
    Map<String, String> before = row(request);

    acquirer.send(request);
    IsoMessage second = acquirer.receive().orElseThrow();

    assertApproved(first, request, "ZX81QL");
    assertApproved(second, request, "ZX81QL");
    assertIssuerGotNothing();
    assertThat(row(request)).isEqualTo(before);
    assertThat(logs.all()).containsExactly(duplicateLine(2, request));
  }

  @Test
  void copyOfADeclinedRequest_getsTheCodeOfTheIssuer() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    atIssuer.send(refusal(answerTo(atIssuer.receive().orElseThrow()), "51"));
    assertCode(acquirer.receive().orElseThrow(), request, "51");

    assertCopyAfterTheEnd_gets(request, "51");
  }

  /** Also when there is a route by now: the request was refused, and stays so. */
  @Test
  void copyOfARefusedRequest_getsTheSameCode_andIsNotForwarded() throws Exception {
    open(LONG);
    route = Optional.empty();
    IsoMessage request = newRequest();
    acquirer.send(request);
    assertCode(acquirer.receive().orElseThrow(), request, "91");
    route = Optional.of("BANK_A");

    assertCopyAfterTheEnd_gets(request, "91");
  }

  @Test
  void copyOfATimedOutRequest_gets68_andQueuesNothing() throws Exception {
    open(Duration.ofMillis(200));
    IsoMessage request = newRequest();
    acquirer.send(request);
    assertThat(atIssuer.receive()).isPresent();
    assertCode(acquirer.receive().orElseThrow(), request, "68");

    assertCopyAfterTheEnd_gets(request, "68");

    assertThat(advices(request)).hasSize(1);
  }

  /** The row keeps the 00 and the authorization code, but the money has been given back. */
  @ParameterizedTest
  @ValueSource(strings = {"REVERSING", "REVERSED"})
  void copyOfAReversedRequest_gets68_andNever00(String state) throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    approve(atIssuer.receive().orElseThrow());
    assertThat(acquirer.receive()).isPresent();
    server.run("UPDATE journal SET state = '" + state + "' WHERE stan = '" + stanIn(request) + "'");
    assertThat(row(request)).containsEntry("response_code", "00");

    assertCopyAfterTheEnd_gets(request, "68");
  }

  @Test
  void copyOfARequestThatWasLeftForwarded_gets68_andQueuesItsReversal() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    leaveForwarded(request);

    acquirer.send(request);

    assertTimedOut(request, "recovered");
    assertIssuerGotNothing();
    assertThat(logs.all())
        .containsExactly(duplicateLine(2, request), logLine("recovered", request));
  }

  /** The 68 promises a reversal, so without the advice the copy gets nothing. */
  @Test
  void leftoverWhoseAdviceCantBeQueued_givesTheCopyNothing() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    leaveForwarded(request);
    server.run("CREATE TRIGGER refuse BEFORE INSERT ON saf FOR EACH ROW EXECUTE FUNCTION refuse()");

    acquirer.send(request);
    awaitCopies(1);
    awaitWorkDone();

    assertAcquirerGetsNothing();
    assertThat(row(request)).containsEntry("state", "FORWARDED");
    assertThat(advices(request)).isEmpty();
  }

  /**
   * The update that the switch had given up commits after all, while the copy times the row out.
   */
  @Test
  void leftoverThatSomebodyElseEnds_givesTheCopyThatEnd() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    leaveForwarded(request);
    try (Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      // Only a lock: an update that has not committed would already stop the insert of the copy.
      TestDatabase.run(
          holder, "SELECT id FROM journal WHERE stan = '" + stanIn(request) + "' FOR UPDATE");
      acquirer.send(request);
      Await.until("the time-out to wait", () -> server.waitingForALock() == 1);
      assertAcquirerGetsNothing();
      TestDatabase.run(
          holder,
          "UPDATE journal SET state = 'APPROVED', response_code = '00', auth_code = 'ZX81QL'"
              + " WHERE stan = '"
              + stanIn(request)
              + "'");
      holder.commit();
    }

    assertApproved(acquirer.receive().orElseThrow(), request, "ZX81QL");
    assertThat(advices(request)).isEmpty();
    assertThat(events(request)).containsExactly("received:new>FORWARDED", "lost_race");
  }

  @Test
  void copyWhenTheJournalCantBeRead_getsNothing() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    leaveForwarded(request);
    // The insert finds its duplicate without this column; reading the row needs it.
    server.run("ALTER TABLE journal RENAME COLUMN pan_key_version TO hidden");
    try (Logs journal = Logs.of(Journal.class)) {
      acquirer.send(request);
      Await.until("the failure", () -> !journal.all().isEmpty());
      awaitWorkDone();
    } finally {
      server.run("ALTER TABLE journal RENAME COLUMN hidden TO pan_key_version");
    }

    assertAcquirerGetsNothing();
    assertThat(row(request)).containsEntry("state", "FORWARDED");
  }

  @ParameterizedTest
  @EnumSource(names = {"PAN", "AMOUNT", "CURRENCY", "PROCESSING_CODE"})
  void otherContentInFlight_gets94_afterTheFirstIsCommitted(Field field) throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    IsoMessage other = withOtherContent(request, field);
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    try (Peer second = Peer.connect(listener.port())) {
      second.send(other);
      awaitCopies(1);
      second.assertNothingArrivesFor(QUIET);
      approve(sent);

      assertCode(second.receive().orElseThrow(), other, "94");
    }
    assertApproved(acquirer.receive().orElseThrow(), request, authCodeOf(sent));
    assertIssuerGotNothing();
    assertThat(logs.all()).containsExactly(duplicateLine(3, request), reusedLine(3, request));
  }

  @ParameterizedTest
  @EnumSource(names = {"PAN", "AMOUNT", "CURRENCY", "PROCESSING_CODE"})
  void otherContentAfterTheEnd_gets94_andLeavesTheRow(Field field) throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    approve(atIssuer.receive().orElseThrow());
    assertThat(acquirer.receive()).isPresent();
    Map<String, String> before = row(request);
    IsoMessage other = withOtherContent(request, field);

    acquirer.send(other);

    assertCode(acquirer.receive().orElseThrow(), other, "94");
    assertIssuerGotNothing();
    assertThat(row(request)).isEqualTo(before);
    assertThat(logs.all()).containsExactly(duplicateLine(2, request), reusedLine(2, request));
  }

  /**
   * The one at work need not be the first of its key. Here it is another purchase with a used key,
   * and the copy that waits for it belongs to the row.
   */
  @Test
  void copyThatMeetsAReusedKeyAtWork_stillGetsTheAnswerOfTheFirst() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    approve(sent);
    assertThat(acquirer.receive()).isPresent();
    IsoMessage other = withOtherContent(request, Field.PAN);
    try (Peer second = Peer.connect(listener.port());
        Connection holder = server.connect()) {
      holder.setAutoCommit(false);
      TestDatabase.run(holder, "LOCK TABLE journal IN EXCLUSIVE MODE");
      second.send(other);
      Await.until("the insert to wait", () -> server.waitingForALock() == 1);
      acquirer.send(request);
      awaitCopies(1);
      holder.rollback();

      assertCode(second.receive().orElseThrow(), other, "94");
      assertApproved(acquirer.receive().orElseThrow(), request, authCodeOf(sent));
    }
    assertIssuerGotNothing();
  }

  /** The row needs its reversal whoever finds it, and 94 is true for this one. */
  @Test
  void otherContentThatFindsALeftover_gets94_andTheRowItsReversal() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    leaveForwarded(request);
    IsoMessage other = withOtherContent(request, Field.AMOUNT);

    acquirer.send(other);

    assertCode(acquirer.receive().orElseThrow(), other, "94");
    assertThat(row(request)).containsEntry("state", "TIMED_OUT").containsEntry("amount", "12345");
    assertThat(advices(request)).hasSize(1);
  }

  /** The hash of the same card is another one then, so nobody can say whether it is a copy. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void rowMadeWithOtherCardKeys_givesTheCopyNothing(boolean leftover) throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    if (leftover) {
      leaveForwarded(request);
    } else {
      acquirer.send(request);
      approve(atIssuer.receive().orElseThrow());
      assertThat(acquirer.receive()).isPresent();
    }
    server.run("UPDATE journal SET pan_key_version = 2 WHERE stan = '" + stanIn(request) + "'");
    Map<String, String> before = row(request);

    acquirer.send(request);
    awaitCopies(1);
    awaitWorkDone();

    assertAcquirerGetsNothing();
    assertIssuerGotNothing();
    assertThat(row(request)).isEqualTo(before);
    assertThat(logs.all())
        .containsExactly(duplicateLine(2, request), logLine("card_key_changed", request));
  }

  /** They take permits of their connection only: no place in flight and no database connection. */
  @Test
  void connectionFullOfCopies_holdsUpNobodyElse_andGetsEveryPermitBack() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    IsoMessage sent = atIssuer.receive().orElseThrow();
    try (Peer full = Peer.connect(listener.port());
        Peer other = Peer.connect(listener.port())) {
      full.send(Collections.nCopies(64, request).toArray(IsoMessage[]::new));
      awaitCopies(64);
      assertThat(listener.connections()).as("premise").anyMatch(c -> c.freePermits() == 0);
      // More than the pool has connections, and all places but one are free.
      assertThat(links.get("BANK_A").orElseThrow().freePlaces()).isEqualTo(PLACES - 1);

      other.send(SampleMessages.of(Mti.NETWORK_REQUEST));
      assertThat(other.receive().orElseThrow().mti()).isEqualTo(Mti.NETWORK_RESPONSE);
      IsoMessage another = newRequest();
      other.send(another);
      approve(atIssuer.receive().orElseThrow());
      assertThat(other.receiveStans(1)).containsExactly(stanIn(another));

      approve(sent);
      for (int i = 0; i < 64; i++) {
        assertApproved(full.receive().orElseThrow(), request, authCodeOf(sent));
      }
      assertThat(acquirer.receiveStans(1)).containsExactly(stanIn(request));
      Await.until(
          "the permits to be back",
          () -> listener.connections().stream().allMatch(c -> c.freePermits() == 64));
    }
    assertIssuerGotNothing();
    assertThat(inHand.size()).as("requests in hand").isZero();
  }

  @Test
  void copyInFlightAtShutdown_getsNothing() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request, request);
    assertThat(atIssuer.receive()).isPresent();
    awaitCopies(1);

    listener.close();

    assertThat(acquirer.receive()).as("the end of the stream").isEmpty();
    assertThat(row(request)).containsEntry("state", "FORWARDED");
    assertThat(inHand.size()).as("requests in hand").isZero();
  }

  /** The two faults that are found before the journal. */
  @Test
  void requestThatCantBeStored_gets30_andLeavesNoRow() throws Exception {
    open(LONG);
    IsoMessage noYear = with(newRequest(), Field.TRANSMISSION_DATE_TIME, "0229093817");
    IsoMessage cardInTheWrongField = newRequest();
    String shortCard = TestCards.generate("999999", 12, new SplittableRandom(26)).digits();
    SortedMap<Integer, String> fields = Wire.fields(cardInTheWrongField);
    fields.put(2, shortCard);
    fields.put(42, shortCard + "   ");

    acquirer.send(noYear, Authorizations.decode(Mti.AUTHORIZATION_REQUEST, fields));

    for (int i = 0; i < 2; i++) {
      assertThat(acquirer.receive().orElseThrow().responseCode())
          .contains(ResponseCode.FORMAT_ERROR);
    }
    assertThat(rows(noYear)).isEmpty();
    assertThat(rows(cardInTheWrongField)).isEmpty();
    assertIssuerGotNothing();
  }

  @Test
  void waitForTheIssuer_isEndedByAnInterrupt_andSendsNothing() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    assertThat(atIssuer.receive()).isPresent();

    listener.close();

    assertThat(acquirer.receive()).as("the end of the stream").isEmpty();
    assertThat(row(request)).containsEntry("state", "FORWARDED");
    assertThat(events(request)).containsExactly("received:new>FORWARDED");
    assertThat(logs.all())
        .containsExactly(
            "event=authorization_interrupted conn=2 mti=0100 stan="
                + stanIn(request)
                + " id="
                + row(request).get("id"));
  }

  /** What an acquirer that sends and then ends its output relies on. */
  @Test
  void answerAfterAHalfClose_stillArrives() throws Exception {
    open(LONG);
    IsoMessage request = newRequest();
    acquirer.send(request);
    acquirer.shutdownOutput();
    IsoMessage sent = atIssuer.receive().orElseThrow();
    approve(sent);

    assertThat(acquirer.receiveStans(1)).containsExactly(stanIn(request));
    assertThat(acquirer.receive()).isEmpty();
  }
}
