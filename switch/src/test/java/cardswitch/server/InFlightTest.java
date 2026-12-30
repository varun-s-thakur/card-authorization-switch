package cardswitch.server;

import static cardswitch.server.Authorizations.answerTo;
import static cardswitch.server.Authorizations.refusal;
import static cardswitch.server.Authorizations.request;
import static cardswitch.server.Authorizations.with;
import static cardswitch.server.TestLinks.proven;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.SampleMessages;
import cardswitch.server.Connection.SendResult;
import cardswitch.server.InFlight.Match;
import cardswitch.server.InFlight.Place;
import cardswitch.server.InFlight.WaitingRequest;
import cardswitch.server.IssuerReply.Answered;
import cardswitch.server.IssuerReply.NoAnswer;
import cardswitch.server.IssuerReply.NotSent;
import cardswitch.server.IssuerReply.Reason;
import cardswitch.server.IssuerReply.StanInUse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(60)
class InFlightTest {

  private static final long SEED = Long.getLong("fuzz.seed", 20_261_224L);
  private static final int PLACES = 256;

  /** Longer than any test runs: a wait that ends was ended by something else. */
  private static final Duration LONG = Duration.ofMinutes(5);

  private static final Duration SHORT = Duration.ofMillis(1);

  private static final Instant NOW = Instant.parse("2026-12-24T09:38:17Z");

  private final TestClock clock = new TestClock(NOW);
  private final List<Long> answerTimes = new CopyOnWriteArrayList<>();
  private final InFlight inFlight = new InFlight(PLACES, clock, answerTimes::add);
  private final InFlight.Requests requests = proven(inFlight.newConnection());
  private final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();

  @AfterEach
  void endHandlers() throws InterruptedException {
    handlers.shutdownNow();
    assertThat(handlers.awaitTermination(10, SECONDS)).as("the handlers ended").isTrue();
  }

  /** Starts an exchange and returns once its request is sent. */
  private Future<IssuerReply> exchange(IsoMessage request) throws InterruptedException {
    CountDownLatch sent = new CountDownLatch(1);
    Future<IssuerReply> reply =
        handlers.submit(() -> {
          try (Place place =
              requests
                  .tryAcquire(_ -> {
                    sent.countDown();
                    return SendResult.MAYBE_SENT;
                  })
                  .orElseThrow()) {
            return place.exchange(request, LONG);
          }
        });
    assertThat(sent.await(10, SECONDS)).as("the request was sent").isTrue();
    return reply;
  }

  private static IssuerReply result(Future<IssuerReply> reply) throws Exception {
    return reply.get(20, SECONDS);
  }

  @Test
  void aRequestWithoutAnAnswerInTime_isCountedByWhatItWas() throws Exception {
    try (Place purchase = requests.tryAcquire(_ -> SendResult.MAYBE_SENT).orElseThrow();
        Place advice = requests.tryAcquireAdvice(_ -> SendResult.MAYBE_SENT).orElseThrow()) {
      assertThat(inFlight.taken()).as("the advice has a place of its own").isEqualTo(1);

      advice.exchange(request(2), SHORT);
      assertThat(inFlight.adviceTimeouts()).isEqualTo(1);
      assertThat(inFlight.timeouts()).isZero();

      purchase.exchange(request(1), SHORT);
      assertThat(inFlight.timeouts()).isEqualTo(1);
    }
    assertThat(inFlight.taken()).isZero();
  }

  @Test
  void anAnswerOrALostLink_isNoTimeout() throws Exception {
    Future<IssuerReply> answered = exchange(request(1));
    requests.match(answerTo(request(1)));
    result(answered);
    Future<IssuerReply> lost = exchange(request(2));
    requests.linkLost();
    result(lost);

    assertThat(inFlight.timeouts()).isZero();
  }

  @Test
  void theAnswerToAPurchase_isTimedFromItsSend() throws Exception {
    // Not 0, and not from some other start: the send takes this long before the answer comes.
    long sending = 5_000_000;
    long before = System.nanoTime();
    try (Place place =
        requests
            .tryAcquire(request -> {
              long start = System.nanoTime();
              while (System.nanoTime() - start < sending) {
                Thread.onSpinWait();
              }
              requests.match(answerTo(request));
              return SendResult.MAYBE_SENT;
            })
            .orElseThrow()) {
      assertThat(place.exchange(request(1), LONG)).isInstanceOf(Answered.class);
    }
    long after = System.nanoTime();

    assertThat(answerTimes).hasSize(1);
    assertThat(answerTimes.getFirst())
        .as("it holds the send, and nothing from outside the exchange")
        .isBetween(sending, after - before);
  }

  @Test
  void aTimeoutALostLinkAndARefusedSend_areNotTimed() throws Exception {
    try (Place place = requests.tryAcquire(_ -> SendResult.MAYBE_SENT).orElseThrow()) {
      assertThat(place.exchange(request(1), SHORT)).isEqualTo(new NoAnswer(Reason.TIMEOUT));
    }
    try (Place place = requests.tryAcquire(_ -> SendResult.NOT_SENT).orElseThrow()) {
      assertThat(place.exchange(request(2), SHORT)).isEqualTo(new NotSent());
    }
    Future<IssuerReply> lost = exchange(request(3));
    requests.linkLost();
    assertThat(result(lost)).isEqualTo(new NoAnswer(Reason.LINK_LOST));

    assertThat(answerTimes).isEmpty();
  }

  @Test
  void theAnswerToAnAdvice_isNotTimed() throws Exception {
    InFlight.Sender answersAtOnce =
        request -> {
          requests.match(answerTo(request));
          return SendResult.MAYBE_SENT;
        };
    try (Place advice = requests.tryAcquireAdvice(answersAtOnce).orElseThrow();
        Place purchase = requests.tryAcquire(answersAtOnce).orElseThrow()) {
      assertThat(advice.exchange(request(1), LONG)).isInstanceOf(Answered.class);
      assertThat(answerTimes).as("after the advice").isEmpty();

      assertThat(purchase.exchange(request(2), LONG)).isInstanceOf(Answered.class);
      assertThat(answerTimes).as("after the purchase").hasSize(1);
    }
  }

  /** The time of an earlier connection stays: a new one has heard nothing yet. */
  @Test
  void onlyAMatch_isHeard_andTheTimeOutlivesItsConnection() {
    InFlight fresh = new InFlight(1, clock, answerTimes::add);
    InFlight.Requests first = fresh.newConnection();
    IsoMessage echo = TestMessages.request(1);
    first.expectAnswerTo(echo);
    assertThat(fresh.lastMatch()).as("of a new connection").isEmpty();
    first.match(with(answerTo(echo), Field.TRANSMISSION_DATE_TIME, "1223093818"));
    assertThat(fresh.lastMatch()).as("after a wrong answer").isEmpty();

    first.match(answerTo(echo));
    assertThat(fresh.lastMatch()).contains(NOW);

    clock.advance(Duration.ofSeconds(5));
    first.match(answerTo(echo));
    first.linkLost();
    fresh.newConnection();
    assertThat(fresh.lastMatch()).as("after a late answer and a new connection").contains(NOW);
  }

  // The table of docs/design.md section 25.

  @Test
  void answerWithEveryEchoedFieldEqual_isHandedOver() throws Exception {
    Future<IssuerReply> reply = exchange(request(1));
    IsoMessage answer = answerTo(request(1));

    assertThat(requests.match(answer)).isEqualTo(new Match.Matched());

    assertThat(result(reply)).isEqualTo(new Answered(answer));
  }

  @Test
  void answerWithAnUnknownStan_matchesNothing() throws Exception {
    Future<IssuerReply> reply = exchange(request(1));

    assertThat(requests.match(answerTo(request(2)))).isEqualTo(new Match.Unknown());

    assertStillWaiting(reply);
  }

  @ParameterizedTest
  @CsvSource({
    "PROCESSING_CODE, 200000",
    "AMOUNT, 000000012346",
    "TRANSMISSION_DATE_TIME, 1223093818",
    "ACQUIRER_ID, 654321",
    "RETRIEVAL_REFERENCE, REF000000002",
    "TERMINAL_ID, TERM0002",
    "CURRENCY, 978",
  })
  void answerThatDiffersInOneEchoedField_isRefusedAndTheRequestKeepsWaiting(
      Field field, String value) throws Exception {
    Future<IssuerReply> reply = exchange(request(1));

    assertThat(requests.match(with(answerTo(request(1)), field, value)))
        .isEqualTo(new Match.Mismatched(List.of(field)));

    assertStillWaiting(reply);
  }

  /** So that a new echoed field can't be left out of the test above. The STAN has its own test. */
  @Test
  void theEchoedFieldsOfAnAuthorizationResponse_areThoseTestedHere() {
    assertThat(Mti.AUTHORIZATION_RESPONSE.echoedFields())
        .containsExactlyInAnyOrder(
            Field.STAN,
            Field.PROCESSING_CODE,
            Field.AMOUNT,
            Field.TRANSMISSION_DATE_TIME,
            Field.ACQUIRER_ID,
            Field.RETRIEVAL_REFERENCE,
            Field.TERMINAL_ID,
            Field.CURRENCY);
  }

  @ParameterizedTest
  @CsvSource({"30", "12"})
  void refusalWithoutSomeEchoedFields_isComparedOnThoseItHas(String code) throws Exception {
    Future<IssuerReply> reply = exchange(request(1));
    IsoMessage refusal = refusal(answerTo(request(1)), code, Field.AMOUNT, Field.CURRENCY);

    assertThat(requests.match(with(refusal, Field.TERMINAL_ID, "TERM0002")))
        .isEqualTo(new Match.Mismatched(List.of(Field.TERMINAL_ID)));
    assertThat(requests.match(refusal)).isEqualTo(new Match.Matched());

    assertThat(result(reply)).isEqualTo(new Answered(refusal));
  }

  @Test
  void refusalWithoutField7Or11_doesNotMatch() throws Exception {
    Future<IssuerReply> reply = exchange(request(1));
    IsoMessage answer = answerTo(request(1));

    assertThat(requests.match(refusal(answer, "30", Field.TRANSMISSION_DATE_TIME)))
        .isEqualTo(new Match.Mismatched(List.of(Field.TRANSMISSION_DATE_TIME)));
    assertThat(requests.match(refusal(answer, "30", Field.STAN))).isEqualTo(new Match.Unknown());

    assertStillWaiting(reply);
  }

  @Test
  void responseOfAnotherType_doesNotMatchARequestWithItsStan() throws Exception {
    Future<IssuerReply> reply = exchange(request(1));

    // Its fields equal those of the 0100, so only the type tells them apart.
    IsoMessage reversalResponse = SampleMessages.of(Mti.REVERSAL_RESPONSE);
    assertThat(reversalResponse.get(Field.STAN)).isEqualTo(request(1).get(Field.STAN));
    assertThat(requests.match(reversalResponse)).isEqualTo(new Match.Unknown());

    assertStillWaiting(reply);
  }

  @Test
  void secondAnswer_matchesNothing() throws Exception {
    Future<IssuerReply> reply = exchange(request(1));
    IsoMessage answer = answerTo(request(1));

    assertThat(requests.match(answer)).isEqualTo(new Match.Matched());
    assertThat(requests.match(answer)).isEqualTo(new Match.Unknown());

    assertThat(result(reply)).isEqualTo(new Answered(answer));
  }

  /** An issuer that takes longer than the wait for one echo would never answer the right one. */
  @Test
  void anyOfTheLastThreeEchoes_canBeAnsweredOnce() {
    List<IsoMessage> echoes = IntStream.rangeClosed(1, 4).mapToObj(TestMessages::request).toList();
    echoes.forEach(requests::expectAnswerTo);

    assertThat(requests.match(answerTo(echoes.get(0)))).isEqualTo(new Match.Unknown());
    for (IsoMessage echo : echoes.subList(1, 4)) {
      assertThat(requests.match(with(answerTo(echo), Field.TRANSMISSION_DATE_TIME, "1223093818")))
          .isEqualTo(new Match.Mismatched(List.of(Field.TRANSMISSION_DATE_TIME)));
      assertThat(requests.match(answerTo(echo))).isEqualTo(new Match.Matched());
      assertThat(requests.match(answerTo(echo))).isEqualTo(new Match.Unknown());
    }
  }

  // Up and down (docs/design.md section 35).

  @Test
  void beforeAnEchoIsAnswered_thereIsNoPlace() {
    InFlight.Requests fresh = inFlight.newConnection();
    IsoMessage echo = TestMessages.request(1);
    fresh.expectAnswerTo(echo);

    assertNoPlace(fresh);
    assertThat(fresh.match(answerTo(TestMessages.request(2)))).isEqualTo(new Match.Unknown());
    assertThat(fresh.match(with(answerTo(echo), Field.TRANSMISSION_DATE_TIME, "1223093818")))
        .isInstanceOf(Match.Mismatched.class);
    assertNoPlace(fresh);
    assertThat(fresh.isProven()).isFalse();

    assertThat(fresh.match(answerTo(echo))).isEqualTo(new Match.Matched());

    // On this thread, which stands for the reader: nobody else had to do anything.
    assertThat(fresh.isProven()).isTrue();
    fresh.tryAcquire(_ -> SendResult.NOT_SENT).orElseThrow().close();
    fresh.tryAcquireAdvice(_ -> SendResult.NOT_SENT).orElseThrow().close();
  }

  private void assertNoPlace(InFlight.Requests connection) {
    assertThat(connection.tryAcquire(_ -> SendResult.NOT_SENT)).isEmpty();
    assertThat(connection.tryAcquireAdvice(_ -> SendResult.NOT_SENT)).isEmpty();
    assertThat(inFlight.freePlaces()).as("free places").isEqualTo(PLACES);
    assertThat(inFlight.freeAdvicePlaces()).as("free places for an advice").isEqualTo(1);
  }

  /** The two orders of the first answer and the end of the connection. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void firstEchoAnsweredAroundTheEndOfTheConnection_givesNoPlaceAfterIt(boolean answeredFirst)
      throws Exception {
    InFlight.Requests fresh = inFlight.newConnection();
    IsoMessage echo = TestMessages.request(1);
    fresh.expectAnswerTo(echo);
    if (answeredFirst) {
      assertThat(fresh.match(answerTo(echo))).isEqualTo(new Match.Matched());
      assertThat(fresh.awaitProvenOrLost(0)).isTrue();
      assertThat(fresh.awaitLost(0)).isFalse();
      fresh.linkLost();
    } else {
      assertThat(fresh.awaitProvenOrLost(0)).isFalse();
      fresh.linkLost();
      assertThat(fresh.awaitProvenOrLost(0)).isTrue();
      assertThat(fresh.isProven()).as("lost, not proven").isFalse();
      assertThat(fresh.match(answerTo(echo))).isEqualTo(new Match.Matched());
    }

    assertThat(fresh.awaitLost(0)).isTrue();
    assertNoPlace(fresh);
  }

  @Test
  void onlyAnAnswerThatMatches_countsAsHeard() throws Exception {
    long before = requests.lastHeard();
    Future<IssuerReply> reply = exchange(request(1));
    requests.expectAnswerTo(TestMessages.request(1));

    var _ = requests.match(answerTo(request(2)));
    var _ = requests.match(answerTo(TestMessages.request(2)));
    var _ = requests.match(with(answerTo(request(1)), Field.CURRENCY, "978"));
    assertThat(requests.lastHeard()).as("unknown and wrong answers").isEqualTo(before);

    assertStillWaiting(reply);
    long afterThePurchase = requests.lastHeard();
    assertThat(afterThePurchase - before).as("time from the last match").isPositive();
    assertThat(requests.match(answerTo(TestMessages.request(1)))).isEqualTo(new Match.Matched());
    assertThat(requests.lastHeard() - afterThePurchase).as("and to the next").isPositive();
  }

  /** Both threads start together, so in some rounds the next echo is sent during the match. */
  @Test
  void lateAnswerToAnEcho_doesNotMakeItForgetTheNext() throws Exception {
    int rounds = 20_000;
    CyclicBarrier together = new CyclicBarrier(2);
    IsoMessage first = TestMessages.request(1);
    IsoMessage second = TestMessages.request(2);
    IsoMessage firstAnswer = answerTo(first);
    IsoMessage secondAnswer = answerTo(second);
    Future<?> linkThread =
        handlers.submit(() -> {
          for (int round = 0; round < rounds; round++) {
            together.await(10, SECONDS);
            requests.expectAnswerTo(second);
            together.await(10, SECONDS);
          }
          return null;
        });

    for (int round = 0; round < rounds; round++) {
      requests.expectAnswerTo(first);
      together.await(10, SECONDS);
      var _ = requests.match(firstAnswer);
      together.await(10, SECONDS);
      assertThat(requests.match(secondAnswer)).as("round %d", round).isEqualTo(new Match.Matched());
    }
    linkThread.get(10, SECONDS);
  }

  @Test
  void echoAndRequestWithTheSameStan_areToldApart() throws Exception {
    requests.expectAnswerTo(TestMessages.request(1));
    Future<IssuerReply> reply = exchange(request(1));

    assertThat(requests.match(answerTo(TestMessages.request(1)))).isEqualTo(new Match.Matched());
    assertStillWaiting(reply);
  }

  // Places.

  @Test
  void whenEveryPlaceIsTaken_thereIsNone() {
    InFlight two = TestLinks.inFlight(2);
    InFlight.Requests connection = proven(two.newConnection());
    Place first = connection.tryAcquire(_ -> SendResult.NOT_SENT).orElseThrow();
    Place second = connection.tryAcquire(_ -> SendResult.NOT_SENT).orElseThrow();

    assertThat(connection.tryAcquire(_ -> SendResult.NOT_SENT)).isEmpty();
    // The places are the issuer's: a new connection has no more of them.
    assertThat(proven(two.newConnection()).tryAcquire(_ -> SendResult.NOT_SENT)).isEmpty();

    first.close();
    first.close();
    assertThat(two.freePlaces()).as("closed twice, given back once").isEqualTo(1);
    second.close();
    assertThat(two.freePlaces()).isEqualTo(2);
  }

  /** The other way round too: an advice takes nothing from the purchases. */
  @Test
  void placeForAnAdvice_isApartFromTheOthers() {
    InFlight two = TestLinks.inFlight(2);
    InFlight.Requests connection = proven(two.newConnection());
    Place first = connection.tryAcquire(_ -> SendResult.NOT_SENT).orElseThrow();
    Place second = connection.tryAcquire(_ -> SendResult.NOT_SENT).orElseThrow();
    assertThat(two.freePlaces()).as("every place is taken").isZero();

    Place advice = connection.tryAcquireAdvice(_ -> SendResult.NOT_SENT).orElseThrow();
    assertThat(connection.tryAcquireAdvice(_ -> SendResult.NOT_SENT)).as("one only").isEmpty();
    assertThat(proven(two.newConnection()).tryAcquireAdvice(_ -> SendResult.NOT_SENT))
        .as("one for the issuer, not for the connection")
        .isEmpty();

    advice.close();
    advice.close();
    assertThat(two.freeAdvicePlaces()).as("closed twice, given back once").isEqualTo(1);
    assertThat(two.freePlaces()).as("given back to where it came from").isZero();
    first.close();
    second.close();
    assertThat(two.freePlaces()).isEqualTo(2);
    assertThat(two.freeAdvicePlaces()).isEqualTo(1);
  }

  @Test
  void lostLink_givesNoPlaceForAnAdvice() {
    requests.linkLost();

    assertThat(requests.tryAcquireAdvice(_ -> SendResult.MAYBE_SENT)).isEmpty();
    assertThat(inFlight.freeAdvicePlaces()).isEqualTo(1);
  }

  @ParameterizedTest
  @EnumSource(names = {"REVERSAL_ADVICE", "REVERSAL_ADVICE_REPEAT"})
  void adviceAndItsRepeat_areAnsweredBy0430_withTheSameField90(Mti type) throws Exception {
    IsoMessage advice = SampleMessages.of(type);
    Future<IssuerReply> reply = exchange(advice);
    String otherOriginal =
        advice.get(Field.ORIGINAL_DATA_ELEMENTS).orElseThrow().replace("0100000001", "0100000002");

    assertThat(requests.match(with(answerTo(advice), Field.ORIGINAL_DATA_ELEMENTS, otherOriginal)))
        .isEqualTo(new Match.Mismatched(List.of(Field.ORIGINAL_DATA_ELEMENTS)));
    assertThat(requests.match(answerTo(advice))).isEqualTo(new Match.Matched());

    assertThat(result(reply)).isEqualTo(new Answered(answerTo(advice)));
  }

  @Test
  void place_isForOneRequest() throws Exception {
    try (Place place = requests.tryAcquire(_ -> SendResult.NOT_SENT).orElseThrow()) {
      assertThat(place.exchange(request(1), SHORT)).isEqualTo(new NotSent());
      assertThatThrownBy(() -> place.exchange(request(2), SHORT))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void stanThatStillWaits_isNotSentAgain() throws Exception {
    Future<IssuerReply> first = exchange(request(1));
    AtomicInteger sent = new AtomicInteger();

    try (Place place =
        requests
            .tryAcquire(_ -> {
              sent.incrementAndGet();
              return SendResult.MAYBE_SENT;
            })
            .orElseThrow()) {
      assertThat(place.exchange(request(1), LONG)).isEqualTo(new StanInUse());
    }

    assertThat(sent).as("requests sent").hasValue(0);
    // The first one's entry is still there.
    assertStillWaiting(first);
  }

  @Test
  void answerAfterTheDeadline_matchesNothing() throws Exception {
    try (Place place = requests.tryAcquire(_ -> SendResult.MAYBE_SENT).orElseThrow()) {
      assertThat(place.exchange(request(1), SHORT)).isEqualTo(new NoAnswer(Reason.TIMEOUT));
    }

    assertThat(requests.match(answerTo(request(1)))).isEqualTo(new Match.Unknown());
    assertThat(requests.waiting()).isZero();
  }

  /** The reader has taken the entry out when the deadline passes, and hands over too late. */
  @Test
  void deadlineBetweenTheRemovalAndTheHandOver_decidesForBothSides() throws Exception {
    HookedMap map = new HookedMap();
    InFlight.Requests hooked = proven(inFlight.newConnection(map));
    CountDownLatch removed = new CountDownLatch(1);
    CountDownLatch gaveUp = new CountDownLatch(1);
    map.afterFirstRemove =
        () -> {
          removed.countDown();
          awaitLatch(gaveUp);
        };
    List<Future<Match>> reader = new ArrayList<>();
    try (Place place =
        hooked
            .tryAcquire(request -> {
              reader.add(handlers.submit(() -> hooked.match(answerTo(request))));
              awaitLatch(removed);
              return SendResult.MAYBE_SENT;
            })
            .orElseThrow()) {
      assertThat(place.exchange(request(1), SHORT)).isEqualTo(new NoAnswer(Reason.TIMEOUT));
    }
    gaveUp.countDown();

    assertThat(reader.getFirst().get(10, SECONDS)).isEqualTo(new Match.Unknown());
  }

  @Test
  void threadThatIsAlreadyInterrupted_sendsNothing() {
    AtomicInteger sent = new AtomicInteger();
    try (Place place = requests.tryAcquire(countingSender(sent)).orElseThrow()) {
      Thread.currentThread().interrupt();
      assertThatThrownBy(() -> place.exchange(request(1), LONG))
          .isInstanceOf(InterruptedException.class);
    }

    assertThat(sent).as("requests sent").hasValue(0);
    assertThat(requests.waiting()).isZero();
  }

  @Test
  void answerDuringTheSend_isHandedOver() throws Exception {
    // The issuer can be faster than the thread that sent.
    try (Place place =
        requests
            .tryAcquire(request -> {
              assertThat(requests.match(answerTo(request))).isEqualTo(new Match.Matched());
              return SendResult.MAYBE_SENT;
            })
            .orElseThrow()) {
      assertThat(place.exchange(request(1), LONG)).isEqualTo(new Answered(answerTo(request(1))));
    }
  }

  // The closing race. A map that stops at a chosen step forces each order.

  @Test
  void linkLostBetweenTheMarkAndTheMap_isNotSent() throws Exception {
    // The whole close runs after the request decided to wait and before it is in the map. A request
    // that looked at the mark first would miss it, and wait for ever.
    HookedMap map = new HookedMap();
    InFlight.Requests hooked = proven(inFlight.newConnection(map));
    map.beforePut = hooked::linkLost;
    AtomicInteger sent = new AtomicInteger();

    try (Place place = hooked.tryAcquire(countingSender(sent)).orElseThrow()) {
      assertThat(place.exchange(request(1), Duration.ofSeconds(5))).isEqualTo(new NotSent());
    }

    assertThat(sent).as("requests sent").hasValue(0);
    assertThat(map).isEmpty();
  }

  @Test
  void requestPutInAfterTheMapWasEmptied_isNotSent() throws Exception {
    // The request comes when the closing thread has just emptied the map. A closing thread that
    // set its mark only after that would leave the request waiting.
    HookedMap map = new HookedMap();
    InFlight.Requests hooked = proven(inFlight.newConnection(map));
    AtomicInteger sent = new AtomicInteger();
    List<IssuerReply> replies = new ArrayList<>();
    try (Place place = hooked.tryAcquire(countingSender(sent)).orElseThrow()) {
      map.afterForEach =
          () -> {
            try {
              replies.add(place.exchange(request(1), Duration.ofSeconds(5)));
            } catch (InterruptedException e) {
              throw new AssertionError(e);
            }
          };

      hooked.linkLost();
    }

    assertThat(replies).containsExactly(new NotSent());
    assertThat(sent).as("requests sent").hasValue(0);
    assertThat(map).isEmpty();
  }

  @Test
  void linkLostAfterTheRequestWasQueued_isNoAnswerAndNeverNotSent() throws Exception {
    // The mark is set and the map empty before the send returns: the request may have left.
    try (Place place =
        requests
            .tryAcquire(_ -> {
              requests.linkLost();
              return SendResult.MAYBE_SENT;
            })
            .orElseThrow()) {
      assertThat(place.exchange(request(1), LONG)).isEqualTo(new NoAnswer(Reason.LINK_LOST));
    }
  }

  @Test
  void linkLostBeforeTheConnectionTookTheRequest_isNotSent() throws Exception {
    try (Place place =
        requests
            .tryAcquire(_ -> {
              requests.linkLost();
              return SendResult.NOT_SENT;
            })
            .orElseThrow()) {
      assertThat(place.exchange(request(1), LONG)).isEqualTo(new NotSent());
    }
  }

  @Test
  void lostLink_endsEveryWaitAndGivesNoMorePlaces() throws Exception {
    List<Future<IssuerReply>> replies = new ArrayList<>();
    for (int stan = 1; stan <= 50; stan++) {
      replies.add(exchange(request(stan)));
    }

    requests.linkLost();

    for (Future<IssuerReply> reply : replies) {
      assertThat(result(reply)).isEqualTo(new NoAnswer(Reason.LINK_LOST));
    }
    assertThat(requests.tryAcquire(_ -> SendResult.MAYBE_SENT)).isEmpty();
    assertThat(inFlight.freePlaces()).isEqualTo(PLACES);
  }

  // Clean-up.

  @Test
  void afterAThousandMixedEndings_everyPlaceIsFree() throws Exception {
    SplittableRandom random = new SplittableRandom(SEED);
    Map<String, Integer> endings = new ConcurrentHashMap<>();
    List<Future<?>> running = new ArrayList<>();
    InFlight.Requests connection = proven(inFlight.newConnection());
    for (int stan = 1; stan <= 1000; stan++) {
      InFlight.Requests current = connection;
      IsoMessage request = request(stan);
      InFlight.Sender sender = senderThatEndsIn(random.nextInt(7), current);
      List<Place> taken = new ArrayList<>();
      Await.until(
          "a free place",
          () -> {
            current.tryAcquire(sender).ifPresent(taken::add);
            return !taken.isEmpty();
          });
      running.add(
          handlers.submit(() -> endings.merge(ending(taken.getFirst(), request), 1, Integer::sum)));
      if (random.nextInt(20) == 0) {
        // A reconnect: places of the old connection still count until they are given back.
        connection.linkLost();
        connection = proven(inFlight.newConnection());
      }
    }
    for (Future<?> one : running) {
      one.get(20, SECONDS);
    }

    assertThat(inFlight.freePlaces())
        .as("free places, fuzz.seed=%d, endings %s", SEED, endings)
        .isEqualTo(PLACES);
    assertThat(connection.waiting()).as("entries left, fuzz.seed=%d", SEED).isZero();
    assertThat(endings.values().stream().mapToInt(Integer::intValue).sum())
        .as("exchanges that ended, fuzz.seed=%d", SEED)
        .isEqualTo(1000);
    assertThat(endings.keySet())
        .as("kinds of ending, fuzz.seed=%d", SEED)
        .contains("Answered", "NotSent", "NoAnswer", "interrupted", "failed");
  }

  private static InFlight.Sender senderThatEndsIn(int ending, InFlight.Requests connection) {
    return request -> {
      switch (ending) {
        case 0, 1 -> {
          var _ = connection.match(answerTo(request));
        }
        case 2 -> {
          var _ = connection.match(with(answerTo(request), Field.CURRENCY, "978"));
        }
        case 3 -> {
          return SendResult.NOT_SENT;
        }
        case 4 -> throw new IllegalStateException("a fault while sending");
        case 5 -> Thread.currentThread().interrupt();
        default -> {} // No answer: the deadline or the end of the link.
      }
      return SendResult.MAYBE_SENT;
    };
  }

  private static String ending(Place taken, IsoMessage request) {
    try (taken) {
      return taken.exchange(request, SHORT).getClass().getSimpleName();
    } catch (InterruptedException e) {
      return "interrupted";
    } catch (IllegalStateException e) {
      return "failed";
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      assertThat(latch.await(20, SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static InFlight.Sender countingSender(AtomicInteger sent) {
    return _ -> {
      sent.incrementAndGet();
      return SendResult.MAYBE_SENT;
    };
  }

  /** The wait can still be ended by the right answer, so nothing ended it before. */
  private void assertStillWaiting(Future<IssuerReply> reply) throws Exception {
    assertThat(reply.isDone()).as("the wait has ended").isFalse();
    assertThat(requests.match(answerTo(request(1)))).isEqualTo(new Match.Matched());
    assertThat(result(reply)).isEqualTo(new Answered(answerTo(request(1))));
  }

  /** Runs a step of a test at a point of the closing race. */
  @SuppressWarnings("serial")
  private static final class HookedMap extends ConcurrentHashMap<String, WaitingRequest> {

    private transient Runnable beforePut = () -> {};
    private transient Runnable afterForEach = () -> {};
    private transient Runnable afterFirstRemove = () -> {};

    @Override
    public WaitingRequest putIfAbsent(String stan, WaitingRequest entry) {
      beforePut.run();
      return super.putIfAbsent(stan, entry);
    }

    @Override
    public boolean remove(Object stan, Object request) {
      boolean removed = super.remove(stan, request);
      Runnable hook = afterFirstRemove;
      afterFirstRemove = () -> {};
      hook.run();
      return removed;
    }

    @Override
    public void forEach(BiConsumer<? super String, ? super WaitingRequest> action) {
      super.forEach(action);
      afterForEach.run();
    }
  }
}
