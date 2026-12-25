package cardswitch.acquirer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Field;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.TestCards;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(60)
class AuthorizationClientTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-23T09:38:17Z"), ZoneOffset.UTC);
  // A run that starts at that time has 495021 as its first trace number.
  private static final String BIN = "99000101";

  private final ByteArrayOutputStream output = new ByteArrayOutputStream();

  private int run(String... args) {
    return run(CLOCK, args);
  }

  private int run(Clock clock, String... args) {
    return AcquirerSimMain.run(args, new PrintStream(output, true, UTF_8), clock);
  }

  private int authorize(int port, String... more) {
    List<String> args =
        new ArrayList<>(List.of("authorize", "--bin", BIN, "--port", Integer.toString(port)));
    args.addAll(List.of(more));
    return run(args.toArray(String[]::new));
  }

  private String output() {
    return output.toString(UTF_8).replace(System.lineSeparator(), "\n");
  }

  /** Answers every request with a code, and keeps the requests. */
  private static FakeSwitch.Behaviour answering(List<IsoMessage> received, ResponseCode... codes) {
    return (request, socket, writer) -> {
      received.add(request);
      writer.write(answer(request, stanOf(request), codes[(received.size() - 1) % codes.length]));
      return true;
    };
  }

  @Test
  void anApprovalAndADecline_bothCountAsAnswered() throws Exception {
    List<IsoMessage> received = new CopyOnWriteArrayList<>();
    FakeSwitch.Behaviour codes =
        answering(received, ResponseCode.APPROVED, ResponseCode.INSUFFICIENT_FUNDS);
    try (FakeSwitch server = new FakeSwitch(codes)) {
      assertThat(authorize(server.port(), "--count", "2")).isZero();
    }

    assertThat(output())
        .contains(
            "sent 0100 stan=495021 card=",
            "recv 0110 stan=495021 rc=00 matched",
            "recv 0110 stan=495022 rc=51 matched",
            "authorize ok: 2/2 answered, 1 approved\n");
  }

  @Test
  void theCardsAreThoseOfTheDeck_inTurn_andArePrintedMaskedOnly() throws Exception {
    List<Pan> deck = TestCards.deck(BIN, 2, 7);
    List<IsoMessage> received = new CopyOnWriteArrayList<>();
    try (FakeSwitch server = new FakeSwitch(answering(received, ResponseCode.APPROVED))) {
      assertThat(
              authorize(
                  server.port(), "--cards", "2", "--seed", "7", "--count", "3", "--amount", "250"))
          .isZero();
    }

    List<Pan> sent = received.stream().map(request -> request.pan().orElseThrow()).toList();
    // A boolean, so that a failure can't print a card number.
    assertThat(sent.equals(List.of(deck.get(0), deck.get(1), deck.get(0)))).isTrue();
    assertThat(received).allMatch(request -> request.amount().orElseThrow() == 250);
    for (Pan card : deck) {
      assertThat(output().contains(card.digits())).as("the full number is printed").isFalse();
      assertThat(output()).contains("card=" + card.masked() + " amount=250");
    }
  }

  @Test
  void theRequest_takesItsTimesFromTheClock() throws Exception {
    List<IsoMessage> received = new CopyOnWriteArrayList<>();
    try (FakeSwitch server = new FakeSwitch(answering(received, ResponseCode.APPROVED))) {
      assertThat(authorize(server.port())).isZero();
    }

    IsoMessage request = received.getFirst();
    assertThat(request.get(Field.TRANSMISSION_DATE_TIME)).contains("1223093817");
    assertThat(request.get(Field.LOCAL_TIME)).contains("093817");
    assertThat(request.get(Field.LOCAL_DATE)).contains("1223");
  }

  /** Otherwise the switch takes the second run's requests for copies and does not answer them. */
  @Test
  void aRunRightAfterAnother_hasOtherTraceNumbers_butTheSameReferences() throws Exception {
    List<IsoMessage> received = new CopyOnWriteArrayList<>();
    // Three requests take at least three milliseconds, so the next run starts no earlier.
    for (Clock clock : List.of(CLOCK, Clock.offset(CLOCK, Duration.ofMillis(3)))) {
      try (FakeSwitch server = new FakeSwitch(answering(received, ResponseCode.APPROVED))) {
        String port = Integer.toString(server.port());
        assertThat(run(clock, "authorize", "--bin", BIN, "--port", port, "--count", "3")).isZero();
      }
    }

    assertThat(received).hasSize(6);
    assertThat(received)
        .extracting(request -> request.get(Field.TRANSMISSION_DATE_TIME).orElseThrow())
        .containsOnly("1223093817");
    assertThat(received).extracting(AuthorizationClientTest::stanOf).doesNotHaveDuplicates();
    assertThat(received)
        .extracting(request -> request.get(Field.RETRIEVAL_REFERENCE).orElseThrow())
        .containsExactly(
            "SIM000000001",
            "SIM000000002",
            "SIM000000003",
            "SIM000000001",
            "SIM000000002",
            "SIM000000003");
  }

  @Test
  void theFirstTraceNumber_isAlwaysValid() {
    assertThat(AuthorizationClient.firstStan(Instant.ofEpochMilli(0))).isEqualTo(1);
    assertThat(AuthorizationClient.firstStan(Instant.ofEpochMilli(999_998))).isEqualTo(999_999);
    assertThat(AuthorizationClient.firstStan(Instant.ofEpochMilli(999_999))).isEqualTo(1);
  }

  @Test
  void anAnswerWithAnotherStan_isUnmatched_andFailsTheRun() throws Exception {
    FakeSwitch.Behaviour otherStan =
        (request, socket, writer) -> {
          writer.write(answer(request, "000999", ResponseCode.APPROVED));
          return false;
        };
    try (FakeSwitch server = new FakeSwitch(otherStan)) {
      assertThat(authorize(server.port())).isEqualTo(1);
    }

    assertThat(output())
        .contains(
            "recv 0110 stan=000999 rc=00 unmatched\n",
            "connection closed stan=495021\n",
            "authorize failed: 0/1 answered, 0 approved\n");
  }

  @Test
  void noAnswer_timesOutAndEndsTheRun() throws Exception {
    try (FakeSwitch server = new FakeSwitch((request, socket, writer) -> true)) {
      assertThat(authorize(server.port(), "--count", "3", "--timeout-ms", "200")).isEqualTo(1);
    }

    assertThat(output())
        .contains("timeout stan=495021 after 200 ms\n", "authorize failed: 0/3 answered")
        .doesNotContain("stan=495022");
  }

  @Test
  void nothingListening_exitsWith2() throws IOException {
    try (Socket taken = new Socket()) {
      taken.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));

      assertThat(authorize(taken.getLocalPort())).isEqualTo(2);
    }
    assertThat(output()).startsWith("acquirer-sim: can't connect to 127.0.0.1:");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "authorize",
        "authorize --bin",
        "authorize --bin 41000101",
        "authorize --bin 99000101 --cards 0",
        "authorize --bin 99000101 --cards 100001",
        "authorize --bin 99000101 --seed x",
        "authorize --bin 99000101 --amount 0",
        "authorize --bin 99000101 --amount 1000000000000",
        "authorize --bin 99000101 --count 0",
        "authorize --bin 99000101 --timeout-ms 0",
        "authorize --bin 99000101 --port 65536",
        "authorize --bin 99000101 --bin 99000101",
        "authorize --bin 99000101 --speed 3"
      })
  void wrongArguments_exitWith2AndShowTheUsage(String arguments) {
    assertThat(run(arguments.split(" "))).isEqualTo(2);
    assertThat(output()).contains("acquirer-sim authorize --bin ");
  }

  @Test
  void aCardNumberTypedAsAnArgument_isNotRepeated() {
    String digits = TestCards.deck(BIN, 1, 1).getFirst().digits();

    for (String option :
        new String[] {"--bin", "--cards", "--seed", "--amount", "--port", "--host"}) {
      String value = option.equals("--seed") ? digits + "x" : digits;
      String[] args =
          option.equals("--bin")
              ? new String[] {"authorize", option, value}
              : new String[] {"authorize", "--bin", BIN, option, value};
      assertThat(run(args)).as(option).isEqualTo(2);
    }
    assertThat(run("authorize", digits, "1")).isEqualTo(2);

    assertThat(output().contains(digits)).as("the full number is printed").isFalse();
  }

  private static String stanOf(IsoMessage request) {
    return request.get(Field.STAN).orElseThrow();
  }

  private static byte[] answer(IsoMessage request, String stan, ResponseCode code) {
    IsoMessage.Builder answer = IsoMessage.builder(Mti.AUTHORIZATION_RESPONSE).responseCode(code);
    if (code == ResponseCode.APPROVED) {
      answer.set(Field.AUTHORIZATION_CODE, "A1B2C3");
    }
    for (Field field : Mti.AUTHORIZATION_RESPONSE.echoedFields()) {
      answer.set(field, field == Field.STAN ? stan : request.get(field).orElseThrow());
    }
    return IsoCodec.encode(answer.build());
  }
}
