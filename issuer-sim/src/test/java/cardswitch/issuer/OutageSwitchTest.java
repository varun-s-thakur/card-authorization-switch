package cardswitch.issuer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.SampleMessages;
import cardswitch.iso.Wire;
import cardswitch.iso.card.TestCards;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import java.util.SortedMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/** The simulator is taken down and brought back while it runs, and loses answers. */
@Timeout(60)
class OutageSwitchTest {

  private static final String BIN = "99000101";
  private static final long SEED = 3;
  private static final Pan CARD = TestCards.deck(BIN, 1, SEED).getFirst();
  private static final long BALANCE = 1_000;

  private static IssuerSimConfig.Builder config() {
    return IssuerSimConfig.builder(BIN).cards(1).seed(SEED).balance(BALANCE).latency(Duration.ZERO);
  }

  private static IssuerSim open(IssuerSimConfig.Builder config) throws IOException {
    return IssuerSim.open(config.build());
  }

  private static byte[] echo(String stan) {
    SortedMap<Integer, String> fields = Wire.fields(SampleMessages.of(Mti.NETWORK_REQUEST));
    fields.put(Field.STAN.number(), stan);
    return Wire.message(Mti.NETWORK_REQUEST.code(), fields);
  }

  private static IsoMessage purchase(long amount, String rrn) {
    return TestClient.authorization(CARD, amount, rrn);
  }

  /** The next answer is that to this echo, so none came before it. */
  private static void assertNextAnswerIsForANewEcho(TestClient client, String stan)
      throws IOException {
    client.send(echo(stan));
    IsoMessage answer = client.receive();
    assertThat(answer.mti()).isEqualTo(Mti.NETWORK_RESPONSE);
    assertThat(answer.get(Field.STAN)).contains(stan);
  }

  private static void assertBuys(IssuerSim sim, long amount, String rrn) throws IOException {
    long before = sim.balance(CARD).orElseThrow();
    try (TestClient client = new TestClient(sim.port())) {
      client.send(purchase(amount, rrn));
      assertThat(client.receive().responseCode()).contains(ResponseCode.APPROVED);
    }
    assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(before - amount));
  }

  private static void awaitDecisions(IssuerSim sim, int count) {
    Await.until(count + " decisions", () -> sim.decisions().size() == count);
  }

  private static void assertRefused(int port) {
    assertThatThrownBy(() -> new TestClient(port).close()).isInstanceOf(ConnectException.class);
  }

  // Each kind, and the way back.

  @Test
  void refuse_closesThePortAndTheConnections_andUpOpensTheSamePort() throws Exception {
    try (IssuerSim sim = open(config())) {
      int port = sim.port();
      assertBuys(sim, 400, "RRN000000001");
      try (TestClient client = new TestClient(port)) {
        assertNextAnswerIsForANewEcho(client, "000001");

        sim.outage(Outage.REFUSE);

        assertThat(client.isClosedByPeer()).isTrue();
      }
      assertRefused(port);
      assertThat(sim.port()).isEqualTo(port);
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(600));

      sim.outage(Outage.NONE);

      assertThat(sim.port()).isEqualTo(port);
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(600));
      assertBuys(sim, 100, "RRN000000002");
    }
  }

  @Test
  void hangUp_closesOldAndNewConnections_andUpTakesThemAgain() throws Exception {
    try (IssuerSim sim = open(config())) {
      assertBuys(sim, 400, "RRN000000001");
      try (TestClient client = new TestClient(sim.port())) {
        assertNextAnswerIsForANewEcho(client, "000001");

        sim.outage(Outage.HANG_UP);

        assertThat(client.isClosedByPeer()).isTrue();
      }
      // More than the cap: a connection that is hung up on gives its permit back.
      for (int i = 0; i < 10; i++) {
        try (TestClient client = new TestClient(sim.port())) {
          assertThat(client.isClosedByPeer()).as("connection %s", i).isTrue();
        }
      }
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(600));

      sim.outage(Outage.NONE);

      assertBuys(sim, 100, "RRN000000002");
    }
  }

  @Test
  void silent_decidesAPurchase_andNeverAnswersIt() throws Exception {
    try (IssuerSim sim = open(config());
        TestClient client = new TestClient(sim.port())) {
      sim.outage(Outage.SILENT);

      client.send(purchase(400, "RRN000000001"));
      awaitDecisions(sim, 1);

      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(600));
      sim.outage(Outage.NONE);
      assertNextAnswerIsForANewEcho(client, "000001");
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(600));
    }
  }

  @Test
  void silent_takesAdvices_givesTheMoneyBackOnce_andAnswersNone() throws Exception {
    IsoMessage purchase = purchase(400, "RRN000000001");
    try (IssuerSim sim = open(config());
        TestClient client = new TestClient(sim.port())) {
      client.send(purchase);
      client.receive();
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(600));
      sim.outage(Outage.SILENT);

      client.send(TestClient.advice(Mti.REVERSAL_ADVICE, purchase, "000900"));
      Await.until("the money is back", () -> sim.balance(CARD).orElseThrow() == BALANCE);
      client.send(TestClient.advice(Mti.REVERSAL_ADVICE_REPEAT, purchase, "000900"));
      Await.until("the repeat is in", () -> sim.advicesSeenBefore() == 1);

      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(BALANCE));
      sim.outage(Outage.NONE);
      assertNextAnswerIsForANewEcho(client, "000001");
    }
  }

  @Test
  void silent_answersNoEcho_andStillAcceptsConnections() throws Exception {
    try (IssuerSim sim = open(config())) {
      sim.outage(Outage.SILENT);
      try (TestClient client = new TestClient(sim.port())) {
        client.send(echo("000001"));
        // The connection reads in order: when this is decided, the echo has been read.
        client.send(purchase(1, "RRN000000001"));
        awaitDecisions(sim, 1);

        sim.outage(Outage.NONE);

        assertNextAnswerIsForANewEcho(client, "000002");
      }
    }
  }

  /** Its time comes after the silence: looking at the kind only then would send it. */
  @Test
  void anAnswerThatWaitsWhenTheSilenceStarts_isLostForGood() throws Exception {
    // The same delay for both, so the first would be sent first.
    try (IssuerSim sim = open(config().slowPercent(100).slowDelay(Duration.ofSeconds(3)));
        TestClient client = new TestClient(sim.port())) {
      client.send(purchase(1, "RRN000000001"));
      awaitDecisions(sim, 1);

      sim.outage(Outage.SILENT);
      sim.outage(Outage.NONE);
      client.send(purchase(1, "RRN000000002"));

      assertThat(client.receive().get(Field.RETRIEVAL_REFERENCE)).contains("RRN000000002");
    }
  }

  // From each kind to each other.

  private static Stream<Arguments> changes() {
    return Arrays.stream(Outage.values())
        .flatMap(from -> Arrays.stream(Outage.values()).map(to -> Arguments.of(from, to)));
  }

  @ParameterizedTest
  @MethodSource("changes")
  void anyKindCanFollowAnyOther(Outage from, Outage to) throws Exception {
    try (IssuerSim sim = open(config())) {
      int port = sim.port();
      assertBuys(sim, 100, "RRN000000001");

      sim.outage(from);
      assertThat(sim.outage()).isEqualTo(from);
      assertIs(sim, from, "RRN000000002");
      sim.outage(to);
      assertThat(sim.outage()).isEqualTo(to);
      assertIs(sim, to, "RRN000000003");
      sim.outage(Outage.NONE);

      assertThat(sim.port()).isEqualTo(port);
      assertBuys(sim, 100, "RRN000000004");
      long decided = sim.decisions().size();
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(BALANCE - 100 * decided));
    }
  }

  private static void assertIs(IssuerSim sim, Outage kind, String rrn) throws IOException {
    switch (kind) {
      case NONE -> assertBuys(sim, 100, rrn);
      case REFUSE -> assertRefused(sim.port());
      case HANG_UP -> {
        try (TestClient client = new TestClient(sim.port())) {
          assertThat(client.isClosedByPeer()).isTrue();
        }
      }
      case SILENT -> {
        int before = sim.decisions().size();
        try (TestClient client = new TestClient(sim.port())) {
          client.send(purchase(100, rrn));
          awaitDecisions(sim, before + 1);
          // It is still silent, so this ends with the connection and not with an answer.
          client.endOutput();
          assertThat(client.isClosedByPeer()).as("no answer").isTrue();
        }
      }
    }
  }

  @Test
  void theKindThatHolds_isLeftAlone() throws Exception {
    try (IssuerSim sim = open(config());
        TestClient client = new TestClient(sim.port());
        CapturedLog log = new CapturedLog()) {
      sim.outage(Outage.NONE);
      assertThat(log.has("event=outage")).isFalse();

      sim.outage(Outage.SILENT);
      sim.outage(Outage.SILENT);

      assertThat(log.lines()).containsOnlyOnce("event=outage kind=silent");
      sim.outage(Outage.NONE);
      assertNextAnswerIsForANewEcho(client, "000001");
    }
  }

  /**
   * The hang-up comes while a connection is being added: its log line comes after the look at the
   * kind and before the connection is in the list of those to close. If the hang-up did not have to
   * wait there, it would miss the connection, which would then stay open.
   */
  @Test
  void aConnectionThatIsBeingAdded_isClosedByAHangUpAtThatMoment() throws Exception {
    AtomicReference<Thread> hangUp = new AtomicReference<>();
    try (IssuerSim sim = open(config());
        CapturedLog _ =
            new CapturedLog(line -> {
              if (line.startsWith("event=connect ")) {
                Thread thread = Thread.ofPlatform().start(() -> hangUp(sim));
                hangUp.set(thread);
                Await.until(
                    "the hang-up waits, or is through",
                    () ->
                        thread.getState() == Thread.State.BLOCKED
                            || thread.getState() == Thread.State.TERMINATED);
              }
            });
        TestClient client = new TestClient(sim.port())) {
      assertThat(client.isClosedByPeer()).isTrue();

      assertThat(hangUp.get().join(Duration.ofSeconds(20))).isTrue();
      assertThat(sim.outage()).isEqualTo(Outage.HANG_UP);
    }
  }

  private static void hangUp(IssuerSim sim) {
    try {
      sim.outage(Outage.HANG_UP);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  // When it returns, the new kind holds.

  /** The write never ends, so the wait for it is seen by its limit. */
  @Test
  void silent_waitsForAnAnswerThatIsBeingWritten() throws Exception {
    try (IssuerSim sim = open(config());
        CapturedLog log = new CapturedLog();
        ServerSocket server = take(0);
        StuckSocket stuck = new StuckSocket(server.getLocalPort(), false);
        TestClient client = new TestClient(server.accept())) {
      sim.admit(stuck);
      client.send(echo("000001"));
      assertThat(stuck.writing.await(20, SECONDS)).as("an answer is being written").isTrue();

      sim.outage(Outage.SILENT);

      assertThat(log.has("event=answer_still_sending")).isTrue();
    }
  }

  /**
   * The sender closes the connection while the reader is busy with a request. The reader never
   * ends, so the wait for it is seen by its limit.
   */
  @Test
  void hangUp_waitsForARequestInHand_alsoIfItsConnectionClosedItself() throws Exception {
    CountDownLatch reading = new CountDownLatch(1);
    CountDownLatch goOn = new CountDownLatch(1);
    try (IssuerSim sim = open(config());
        CapturedLog log =
            new CapturedLog(line -> {
              // Logged by the reader, in the middle of a request.
              if (line.startsWith("event=unreadable_message")) {
                reading.countDown();
                awaitQuietly(goOn);
              }
            });
        ServerSocket server = take(0);
        StuckSocket stuck = new StuckSocket(server.getLocalPort(), true);
        TestClient client = new TestClient(server.accept())) {
      sim.admit(stuck);
      client.send(echo("000001"));
      client.send(Wire.message("0999", Wire.fields(SampleMessages.of(Mti.NETWORK_REQUEST))));
      assertThat(reading.await(20, SECONDS)).isTrue();
      assertThat(stuck.writing.await(20, SECONDS)).isTrue();
      stuck.letGo.countDown();
      Await.until("the failed write", () -> log.has("reason=write_failed"));
      try {
        sim.outage(Outage.HANG_UP);

        assertThat(log.has("error=threads_left reason=outage")).isTrue();
      } finally {
        goOn.countDown();
      }
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      assertThat(latch.await(30, SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  // The port is taken while it is closed.

  private static ServerSocket take(int port) throws IOException {
    return new ServerSocket(port, 1, InetAddress.getLoopbackAddress());
  }

  @Test
  void aPortThatSomebodyTook_staysClosed_andALaterUpWorks() throws Exception {
    try (IssuerSim sim = open(config().reopenWait(Duration.ofMillis(200)));
        CapturedLog log = new CapturedLog()) {
      assertBuys(sim, 400, "RRN000000001");
      sim.outage(Outage.REFUSE);
      try (ServerSocket _ = take(sim.port())) {
        sim.outage(Outage.NONE);

        assertThat(log.has("event=listen_failed port=" + sim.port())).isTrue();
        assertThat(sim.outage()).isEqualTo(Outage.REFUSE);
        assertThat(log.has("event=outage kind=none")).isFalse();
      }

      sim.outage(Outage.NONE);

      assertThat(sim.outage()).isEqualTo(Outage.NONE);
      assertBuys(sim, 100, "RRN000000002");
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(500));
      assertThat(log.has("event=accept_failed")).as("the closed port is no fault").isFalse();
    }
  }

  @Test
  void aPortThatIsFreedInTime_isOpenedAgain() throws Exception {
    try (IssuerSim sim = open(config().reopenWait(Duration.ofMinutes(1)));
        ExecutorService executor = Executors.newSingleThreadExecutor()) {
      sim.outage(Outage.REFUSE);
      Future<?> up;
      try (ServerSocket _ = take(sim.port())) {
        up = startUp(sim, executor);
      }
      up.get(30, SECONDS);

      assertThat(sim.outage()).isEqualTo(Outage.NONE);
      assertBuys(sim, 100, "RRN000000001");
    }
  }

  /** Starts the way back, and returns when it has found the port taken. */
  private static Future<?> startUp(IssuerSim sim, ExecutorService executor) {
    List<Thread> thread = new ArrayList<>();
    Future<?> up =
        executor.submit(() -> {
          synchronized (thread) {
            thread.add(Thread.currentThread());
          }
          sim.outage(Outage.NONE);
          return null;
        });
    Await.until(
        "the wait for the port",
        () -> {
          synchronized (thread) {
            return !thread.isEmpty() && thread.getFirst().getState() == Thread.State.TIMED_WAITING;
          }
        });
    return up;
  }

  // Close.

  @ParameterizedTest
  @EnumSource
  void close_endsAll_duringEachKind(Outage kind) throws Exception {
    try (CapturedLog log = new CapturedLog()) {
      IssuerSim sim = open(config());
      try (TestClient client = new TestClient(sim.port())) {
        assertNextAnswerIsForANewEcho(client, "000001");
        sim.outage(kind);

        sim.close();

        assertThat(client.isClosedByPeer()).isTrue();
      } finally {
        sim.close();
      }
      assertRefused(sim.port());
      assertThat(log.has("event=stop")).isTrue();
      // It would name threads that did not end.
      assertThat(log.lines()).noneMatch(line -> line.contains("event=bug"));

      sim.outage(kind == Outage.NONE ? Outage.SILENT : Outage.NONE);
      assertThat(sim.outage()).as("nothing changes after the end").isEqualTo(kind);
      assertRefused(sim.port());
    }
  }

  /** The change has the port and the connection in hand, and is stopped in the middle. */
  @Test
  void close_waitsForAChangeThatIsRunning() throws Exception {
    AtomicBoolean closedMeanwhile = new AtomicBoolean();
    AtomicReference<Thread> closer = new AtomicReference<>();
    IssuerSim sim = open(config());
    try (CapturedLog log =
            new CapturedLog(line -> {
              if (line.contains("reason=outage")) {
                Thread thread = Thread.ofPlatform().start(sim::close);
                closer.set(thread);
                closedMeanwhile.set(endsSoon(thread));
              }
            });
        TestClient client = new TestClient(sim.port())) {
      assertNextAnswerIsForANewEcho(client, "000001");

      sim.outage(Outage.REFUSE);

      assertThat(closer.get().join(Duration.ofSeconds(20))).isTrue();
      assertThat(closedMeanwhile).as("close returned before the change").isFalse();
      assertThat(log.has("event=bug")).isFalse();
    } finally {
      sim.close();
    }
  }

  /** The limit only gives a wrong close the time to show itself: a right one never ends here. */
  private static boolean endsSoon(Thread thread) {
    try {
      return thread.join(Duration.ofMillis(300));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  @Test
  void close_endsTheWaitForAPortThatIsTaken() throws Exception {
    IssuerSim sim = open(config().reopenWait(Duration.ofMinutes(10)));
    try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
      sim.outage(Outage.REFUSE);
      try (ServerSocket _ = take(sim.port())) {
        Future<?> up = startUp(sim, executor);

        sim.close();

        up.get(20, SECONDS);
        assertThat(sim.outage()).isEqualTo(Outage.REFUSE);
      } finally {
        sim.close();
      }
    }
  }

  // Lost answers.

  private static List<String> rrns(int count) {
    return IntStream.range(0, count).mapToObj("R%011d"::formatted).toList();
  }

  @Test
  void dropPercent100_losesTheAnswerButNotTheDecision_andNeverThatOfARepeatOrAnEcho()
      throws Exception {
    IsoMessage purchase = purchase(400, "RRN000000001");
    try (IssuerSim sim = open(config().dropPercent(100));
        TestClient client = new TestClient(sim.port())) {
      client.send(purchase);
      assertNextAnswerIsForANewEcho(client, "000001");
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(600));
      assertThat(sim.answersDropped()).isEqualTo(1);

      client.send(TestClient.advice(Mti.REVERSAL_ADVICE, purchase, "000900"));
      assertNextAnswerIsForANewEcho(client, "000002");
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(BALANCE));
      assertThat(sim.answersDropped()).isEqualTo(2);

      client.send(TestClient.advice(Mti.REVERSAL_ADVICE_REPEAT, purchase, "000900"));
      assertThat(client.receive().mti()).isEqualTo(Mti.REVERSAL_ADVICE_RESPONSE);
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(BALANCE));
      assertThat(sim.advicesSeenBefore()).isEqualTo(1);
      assertThat(sim.answersDropped()).isEqualTo(2);
    }
  }

  @Test
  void dropPercent0_losesNothing() throws Exception {
    try (IssuerSim sim = open(config());
        TestClient client = new TestClient(sim.port())) {
      for (String rrn : rrns(50)) {
        IsoMessage purchase = purchase(1, rrn);
        client.send(purchase);
        assertThat(client.receive().mti()).isEqualTo(Mti.AUTHORIZATION_RESPONSE);
        client.send(TestClient.advice(Mti.REVERSAL_ADVICE, purchase, "000900"));
        assertThat(client.receive().mti()).isEqualTo(Mti.REVERSAL_ADVICE_RESPONSE);
      }
      assertThat(sim.answersDropped()).isZero();
    }
  }

  /** Of 40 purchases, sent in this order, those that got an answer. */
  private static List<String> answered(List<String> rrns) throws IOException {
    List<String> answered = new ArrayList<>();
    try (IssuerSim sim = open(config().dropPercent(50));
        TestClient client = new TestClient(sim.port())) {
      for (String rrn : rrns) {
        client.send(purchase(1, rrn));
      }
      client.send(echo("000001"));
      IsoMessage answer = client.receive();
      while (answer.mti() == Mti.AUTHORIZATION_RESPONSE) {
        answered.add(answer.get(Field.RETRIEVAL_REFERENCE).orElseThrow());
        answer = client.receive();
      }
      assertThat(sim.answersDropped()).isEqualTo(rrns.size() - answered.size());
    }
    return answered;
  }

  @Test
  void theSameSeed_losesTheSameAnswers_inAnyOrderOfArrival() throws Exception {
    List<String> rrns = rrns(40);

    List<String> answered = answered(rrns);

    assertThat(answered).hasSizeBetween(1, rrns.size() - 1);
    assertThat(answered(rrns.reversed())).containsExactlyInAnyOrderElementsOf(answered);
  }

  /** With unrelated choices of 50% each, a quarter of the requests is picked by both. */
  @Test
  void theChoices_areUnrelated() {
    List<String> rrns = rrns(10_000);
    for (Chance.Choice lost :
        List.of(Chance.Choice.LOSE_AUTHORIZATION, Chance.Choice.LOSE_ADVICE)) {
      for (Chance.Choice other : Chance.Choice.values()) {
        if (other != lost) {
          long both =
              rrns.stream()
                  .filter(rrn -> Chance.picks(SEED, rrn, lost, 50))
                  .filter(rrn -> Chance.picks(SEED, rrn, other, 50))
                  .count();

          assertThat(both).as("%s and %s", lost, other).isBetween(2_300L, 2_700L);
        }
      }
    }
  }
}
