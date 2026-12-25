package cardswitch.issuer;

import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.SampleMessages;
import cardswitch.iso.Wire;
import cardswitch.iso.card.TestCards;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.SortedMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class IssuerSimTest {

  private static final String BIN = "99000101";
  private static final long SEED = 3;
  private static final List<Pan> CARDS = TestCards.deck(BIN, 5, SEED);
  private static final Pan CARD = CARDS.getFirst();

  private static IssuerSimConfig.Builder config() {
    return IssuerSimConfig.builder(BIN).cards(5).seed(SEED).latency(Duration.ZERO);
  }

  private static IssuerSim open(IssuerSimConfig.Builder config) throws IOException {
    return IssuerSim.open(config.build());
  }

  private static IsoMessage echo() {
    return SampleMessages.of(Mti.NETWORK_REQUEST);
  }

  @Test
  void anEcho_isAnsweredWith0810AndCode00() throws IOException {
    try (IssuerSim sim = open(config());
        TestClient client = new TestClient(sim.port())) {
      client.send(echo());
      IsoMessage answer = client.receive();

      assertThat(answer.mti()).isEqualTo(Mti.NETWORK_RESPONSE);
      assertThat(answer.responseCode()).contains(ResponseCode.APPROVED);
      assertThat(answer.get(Field.STAN)).isEqualTo(echo().get(Field.STAN));
    }
  }

  @Test
  void anApproval_echoesEveryField_addsField38_andLowersTheBalance() throws IOException {
    try (IssuerSim sim = open(config().balance(1_000));
        TestClient client = new TestClient(sim.port())) {
      IsoMessage request = TestClient.authorization(CARD, 400, "RRN000000001");
      client.send(request);
      IsoMessage answer = client.receive();

      assertThat(answer.mti()).isEqualTo(Mti.AUTHORIZATION_RESPONSE);
      for (Field field : Mti.AUTHORIZATION_RESPONSE.echoedFields()) {
        assertThat(answer.get(field)).as("field %s", field.number()).isEqualTo(request.get(field));
      }
      assertThat(answer.responseCode()).contains(ResponseCode.APPROVED);
      assertThat(answer.get(Field.AUTHORIZATION_CODE)).isPresent();
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(600));
      assertThat(sim.decisions())
          .containsExactly(new IssuerSim.Answered("RRN000000001", ResponseCode.APPROVED));
    }
  }

  @Test
  void aDecline_hasNoField38() throws IOException {
    try (IssuerSim sim = open(config().limit(10));
        TestClient client = new TestClient(sim.port())) {
      client.send(TestClient.authorization(CARD, 11, "RRN000000001"));
      IsoMessage answer = client.receive();

      assertThat(answer.responseCode()).contains(ResponseCode.EXCEEDS_LIMIT);
      assertThat(answer.has(Field.AUTHORIZATION_CODE)).isFalse();
    }
  }

  @Test
  void aSlowAnswer_doesNotHoldUpAFastOneThatCameLater() throws IOException {
    String slow = rrnThat(true);
    String fast = rrnThat(false);
    try (IssuerSim sim = open(config().slowPercent(50).slowDelay(Duration.ofSeconds(3)));
        TestClient client = new TestClient(sim.port())) {
      client.send(TestClient.authorization(CARD, 1, slow));
      client.send(TestClient.authorization(CARD, 1, fast));

      assertThat(client.receive().get(Field.RETRIEVAL_REFERENCE)).contains(fast);
      assertThat(client.receive().get(Field.RETRIEVAL_REFERENCE)).contains(slow);
    }
  }

  private static String rrnThat(boolean slow) {
    return IntStream.range(0, 1_000)
        .mapToObj(i -> "R%011d".formatted(i))
        .filter(rrn -> Chance.picks(SEED, rrn, Chance.Choice.SLOW, 50) == slow)
        .findFirst()
        .orElseThrow();
  }

  /** The advice as the switch sends it, for a request it has sent before. */
  private static IsoMessage advice(Mti type, IsoMessage original, String stan) {
    SortedMap<Integer, String> fields = Wire.fields(original);
    fields.put(
        Field.ORIGINAL_DATA_ELEMENTS.number(),
        "0100"
            + fields.get(Field.STAN.number())
            + fields.get(Field.TRANSMISSION_DATE_TIME.number())
            + "0".repeat(11 - fields.get(Field.ACQUIRER_ID.number()).length())
            + fields.get(Field.ACQUIRER_ID.number())
            + "0".repeat(11));
    fields.put(Field.STAN.number(), stan);
    IsoMessage.Builder advice = IsoMessage.builder(type).pan(original.pan().orElseThrow());
    for (Field field : Field.values()) {
      if (field != Field.PAN && fields.containsKey(field.number())) {
        advice.set(field, fields.get(field.number()));
      }
    }
    return advice.build();
  }

  private static void assertConfirms(IsoMessage answer, IsoMessage advice) {
    assertThat(answer.mti()).isEqualTo(Mti.REVERSAL_ADVICE_RESPONSE);
    assertThat(answer.responseCode()).contains(ResponseCode.APPROVED);
    for (Field field : Mti.REVERSAL_ADVICE_RESPONSE.echoedFields()) {
      assertThat(answer.get(field)).as("field %s", field.number()).isEqualTo(advice.get(field));
    }
  }

  @Test
  void anAdviceAndItsRepeat_areConfirmed_andGiveTheMoneyBackOnce() throws IOException {
    try (IssuerSim sim = open(config().balance(1_000));
        TestClient client = new TestClient(sim.port())) {
      IsoMessage request = TestClient.authorization(CARD, 400, "RRN000000001");
      client.send(request);
      client.receive();
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(600));

      for (Mti type : List.of(Mti.REVERSAL_ADVICE, Mti.REVERSAL_ADVICE_REPEAT)) {
        IsoMessage advice = advice(type, request, "000900");
        client.send(advice);

        assertConfirms(client.receive(), advice);
        assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(1_000));
      }
      assertThat(sim.requestsSeenBefore()).isZero();
    }
  }

  /** The race of the two is in {@link IssuerRulesTest}; here they may also come one by one. */
  @Test
  void anAdviceAndItsRepeatOverTwoConnections_giveTheMoneyBackOnce() throws IOException {
    try (IssuerSim sim = open(config().balance(1_000));
        TestClient one = new TestClient(sim.port());
        TestClient other = new TestClient(sim.port())) {
      IsoMessage request = TestClient.authorization(CARD, 400, "RRN000000001");
      one.send(request);
      one.receive();

      IsoMessage first = advice(Mti.REVERSAL_ADVICE, request, "000900");
      IsoMessage second = advice(Mti.REVERSAL_ADVICE_REPEAT, request, "000900");
      one.send(first);
      other.send(second);

      assertConfirms(one.receive(), first);
      assertConfirms(other.receive(), second);
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(1_000));
    }
  }

  @Test
  void anAdviceForAnUnknownRequest_isConfirmed_andTheRequestThenGets05() throws IOException {
    try (IssuerSim sim = open(config().balance(1_000));
        TestClient client = new TestClient(sim.port())) {
      IsoMessage request = TestClient.authorization(CARD, 400, "RRN000000001");
      IsoMessage advice = advice(Mti.REVERSAL_ADVICE, request, "000900");
      client.send(advice);
      assertConfirms(client.receive(), advice);

      client.send(request);

      assertThat(client.receive().responseCode()).contains(ResponseCode.DO_NOT_HONOUR);
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(1_000));
    }
  }

  @Test
  void aRequestThatComesTwice_isCounted() throws IOException {
    try (IssuerSim sim = open(config().balance(1_000));
        TestClient client = new TestClient(sim.port())) {
      for (int i = 0; i < 2; i++) {
        client.send(TestClient.authorization(CARD, 400, "RRN000000001"));
        assertThat(client.receive().responseCode()).contains(ResponseCode.APPROVED);
      }

      assertThat(sim.requestsSeenBefore()).isEqualTo(1);
      assertThat(sim.balance(CARD)).isEqualTo(OptionalLong.of(200));
    }
  }

  @Test
  void anAdviceWithAMissingField_gets30() throws IOException {
    SortedMap<Integer, String> fields = Wire.fields(SampleMessages.of(Mti.REVERSAL_ADVICE));
    fields.remove(Field.ORIGINAL_DATA_ELEMENTS.number());
    try (IssuerSim sim = open(config());
        TestClient client = new TestClient(sim.port())) {
      client.send(Wire.message(Mti.REVERSAL_ADVICE.code(), fields));

      assertThat(client.receive().responseCode()).contains(ResponseCode.FORMAT_ERROR);
    }
  }

  /** The switch sends none of these: it answers an acquirer's reversal by itself. */
  @Test
  void aReversalRequest_gets12() throws IOException {
    try (IssuerSim sim = open(config());
        TestClient client = new TestClient(sim.port())) {
      client.send(SampleMessages.of(Mti.REVERSAL_REQUEST));
      IsoMessage answer = client.receive();

      assertThat(answer.mti()).isEqualTo(Mti.REVERSAL_RESPONSE);
      assertThat(answer.responseCode()).contains(ResponseCode.INVALID_TRANSACTION);
    }
  }

  @Test
  void anEchoWithAnotherField70_gets12() throws IOException {
    SortedMap<Integer, String> fields = Wire.fields(echo());
    fields.put(Field.NETWORK_MANAGEMENT_CODE.number(), "001");
    try (IssuerSim sim = open(config());
        TestClient client = new TestClient(sim.port())) {
      client.send(Wire.message(Mti.NETWORK_REQUEST.code(), fields));

      assertThat(client.receive().responseCode()).contains(ResponseCode.INVALID_TRANSACTION);
    }
  }

  @Test
  void aRequestWithAMissingField_gets30_andTakesNoMoney() throws IOException {
    SortedMap<Integer, String> fields =
        Wire.fields(TestClient.authorization(CARD, 1, "RRN000000001"));
    fields.remove(Field.RETRIEVAL_REFERENCE.number());
    try (IssuerSim sim = open(config());
        TestClient client = new TestClient(sim.port())) {
      client.send(Wire.message(Mti.AUTHORIZATION_REQUEST.code(), fields));

      assertThat(client.receive().responseCode()).contains(ResponseCode.FORMAT_ERROR);
      assertThat(sim.decisions()).isEmpty();
    }
  }

  @Test
  void unreadableMessagesAndResponses_areDropped_andTheConnectionStaysOpen() throws IOException {
    try (IssuerSim sim = open(config());
        TestClient client = new TestClient(sim.port())) {
      client.send(Wire.message("0999", Wire.fields(echo())));
      client.send(SampleMessages.of(Mti.NETWORK_RESPONSE));
      client.send(Wire.message(Mti.NETWORK_RESPONSE.code(), Wire.fields(echo())));
      SortedMap<Integer, String> last = Wire.fields(echo());
      last.put(Field.STAN.number(), "000777");
      client.send(Wire.message(Mti.NETWORK_REQUEST.code(), last));

      // The only answer is the last echo's.
      IsoMessage answer = client.receive();
      assertThat(answer.get(Field.STAN)).contains("000777");
      assertThat(answer.responseCode()).contains(ResponseCode.APPROVED);
    }
  }

  @Test
  void aBadFrameLength_closesTheConnection() throws IOException {
    try (IssuerSim sim = open(config());
        TestClient client = new TestClient(sim.port())) {
      client.sendRaw((byte) 0, (byte) 1);

      assertThat(client.isClosedByPeer()).isTrue();
    }
  }

  @Test
  void aSilentConnection_isClosedAfterTheIdleTimeout() throws IOException {
    try (IssuerSim sim = open(config().idleTimeout(Duration.ofMillis(200)));
        TestClient client = new TestClient(sim.port())) {
      assertThat(client.isClosedByPeer()).isTrue();
    }
  }

  @Test
  void theNinthConnection_isClosedAtOnce() throws IOException {
    try (IssuerSim sim = open(config())) {
      List<TestClient> clients = new ArrayList<>();
      try {
        for (int i = 0; i < 8; i++) {
          TestClient client = new TestClient(sim.port());
          clients.add(client);
          // An answer shows that the connection was taken in.
          client.send(echo());
          assertThat(client.receive().responseCode()).contains(ResponseCode.APPROVED);
        }
        TestClient ninth = new TestClient(sim.port());
        clients.add(ninth);

        assertThat(ninth.isClosedByPeer()).isTrue();
      } finally {
        for (TestClient client : clients) {
          client.close();
        }
      }
    }
  }

  @Test
  void oneAnswerTooManyWaiting_closesTheConnection() throws IOException {
    try (IssuerSim sim = open(config().maxWaiting(2).latency(Duration.ofMinutes(10)));
        TestClient client = new TestClient(sim.port())) {
      client.send(echo());
      client.send(echo());
      client.send(echo());

      assertThat(client.isClosedByPeer()).isTrue();
    }
  }

  @Test
  void answeredRequests_noLongerCountAsWaiting() throws IOException {
    try (IssuerSim sim = open(config().maxWaiting(2));
        TestClient client = new TestClient(sim.port())) {
      for (int i = 0; i < 10; i++) {
        client.send(echo());

        assertThat(client.receive().responseCode()).contains(ResponseCode.APPROVED);
      }
    }
  }

  @Test
  void onlyTheLastDecisionsAreKept() throws IOException {
    try (IssuerSim sim = open(config().keptDecisions(2));
        TestClient client = new TestClient(sim.port())) {
      for (String rrn : List.of("RRN000000001", "RRN000000002", "RRN000000003")) {
        client.send(TestClient.authorization(CARD, 1, rrn));
        client.receive();
      }

      assertThat(sim.decisions())
          .extracting(IssuerSim.Answered::rrn)
          .containsExactly("RRN000000002", "RRN000000003");
    }
  }

  @Test
  void close_endsOpenConnections() throws IOException {
    IssuerSim sim = open(config().latency(Duration.ofMinutes(10)));
    try (TestClient client = new TestClient(sim.port())) {
      client.send(TestClient.authorization(CARD, 1, "RRN000000001"));
      // Waits until the request is in. Its answer is then waiting, or about to be.
      long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (sim.decisions().isEmpty()) {
        assertThat(System.nanoTime() - deadline).as("the request arrived in time").isNegative();
        Thread.onSpinWait();
      }
      sim.close();

      assertThat(client.isClosedByPeer()).isTrue();
    } finally {
      sim.close();
    }
  }

  @Test
  void noLogLine_holdsAFullCardNumber() throws IOException {
    List<String> lines = new CopyOnWriteArrayList<>();
    Handler handler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            lines.add(record.getMessage());
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    Logger logger = Logger.getLogger("cardswitch.issuer");
    Level level = logger.getLevel();
    logger.setLevel(Level.ALL);
    logger.addHandler(handler);
    try (IssuerSim sim = open(config());
        TestClient client = new TestClient(sim.port())) {
      client.send(TestClient.authorization(CARD, 1, "RRN000000001"));
      client.receive();
      SortedMap<Integer, String> fields =
          Wire.fields(TestClient.authorization(CARD, 1, "RRN000000002"));
      fields.remove(Field.AMOUNT.number());
      client.send(Wire.message(Mti.AUTHORIZATION_REQUEST.code(), fields));
      client.receive();
      IsoMessage request = TestClient.authorization(CARDS.get(1), 1, "RRN000000003");
      client.send(advice(Mti.REVERSAL_ADVICE, request, "000900"));
      client.receive();
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(level);
    }

    for (Pan card : CARDS.subList(0, 2)) {
      // Premise: the card was logged, masked.
      assertThat(lines.stream().anyMatch(line -> line.contains(card.masked()))).isTrue();
      // A boolean, so that a failure does not print the number.
      assertThat(lines.stream().anyMatch(line -> line.contains(card.digits()))).isFalse();
    }
  }
}
