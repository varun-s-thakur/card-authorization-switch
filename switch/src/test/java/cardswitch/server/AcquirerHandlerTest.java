package cardswitch.server;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.SampleMessages;
import cardswitch.iso.Wire;
import cardswitch.server.MessageHandler.FaultEffect;
import java.util.Arrays;
import java.util.List;
import java.util.SortedMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class AcquirerHandlerTest {

  private static final long CONNECTION = 7;

  private final AcquirerHandler handler = new AcquirerHandler();

  private static SortedMap<Integer, String> sample(Mti mti) {
    return Wire.fields(SampleMessages.of(mti));
  }

  private MessageHandler.Outcome handle(Mti mti, SortedMap<Integer, String> fields) {
    return handler.handle(CONNECTION, IsoCodec.decode(Wire.message(mti.code(), fields)));
  }

  private MessageHandler.Outcome handle(IsoMessage message) {
    return handler.handle(CONNECTION, IsoCodec.decode(IsoCodec.encode(message)));
  }

  /** The answer, after checking that the switch can send it and a peer can read it. */
  private static IsoMessage answer(MessageHandler.Outcome outcome) {
    IsoMessage answer = outcome.answer().orElseThrow();
    assertThat(IsoCodec.decode(IsoCodec.encode(answer))).isEqualTo(new DecodeResult.Valid(answer));
    return answer;
  }

  private static void assertAnswer(
      MessageHandler.Outcome outcome, Mti mti, ResponseCode code, FaultEffect effect) {
    IsoMessage answer = answer(outcome);
    assertThat(answer.mti()).isEqualTo(mti);
    assertThat(answer.responseCode()).contains(code);
    assertThat(outcome.effect()).isEqualTo(effect);
  }

  private static void assertDropped(MessageHandler.Outcome outcome, FaultEffect effect) {
    assertThat(outcome.answer()).isEmpty();
    assertThat(outcome.effect()).isEqualTo(effect);
  }

  @Test
  void echo_isApprovedAndEchoesFields7And11And70() {
    MessageHandler.Outcome outcome = handle(SampleMessages.of(Mti.NETWORK_REQUEST));

    assertAnswer(outcome, Mti.NETWORK_RESPONSE, ResponseCode.APPROVED, FaultEffect.RESET);
    assertThat(Wire.fields(answer(outcome)))
        .containsOnlyKeys(7, 11, 39, 70)
        .containsEntry(7, "1223093817")
        .containsEntry(11, "000001")
        .containsEntry(70, "301");
  }

  @Test
  void echoWithAnotherNetworkCode_isAnInvalidTransaction() {
    SortedMap<Integer, String> fields = sample(Mti.NETWORK_REQUEST);
    fields.put(70, "001");

    MessageHandler.Outcome outcome = handle(Mti.NETWORK_REQUEST, fields);

    assertAnswer(outcome, Mti.NETWORK_RESPONSE, ResponseCode.INVALID_TRANSACTION, FaultEffect.ADD);
    assertThat(answer(outcome).get(Field.NETWORK_MANAGEMENT_CODE)).contains("001");
  }

  @Test
  void echoWithAMalformedStan_isAFormatErrorThatLeavesTheStanOut() {
    SortedMap<Integer, String> fields = sample(Mti.NETWORK_REQUEST);
    fields.put(11, "00000A");

    MessageHandler.Outcome outcome = handle(Mti.NETWORK_REQUEST, fields);

    assertAnswer(outcome, Mti.NETWORK_RESPONSE, ResponseCode.FORMAT_ERROR, FaultEffect.ADD);
    assertThat(Wire.fields(answer(outcome))).containsOnlyKeys(7, 39, 70);
  }

  @Test
  void echoWithoutField7_isAFormatError() {
    SortedMap<Integer, String> fields = sample(Mti.NETWORK_REQUEST);
    fields.remove(7);

    MessageHandler.Outcome outcome = handle(Mti.NETWORK_REQUEST, fields);

    assertAnswer(outcome, Mti.NETWORK_RESPONSE, ResponseCode.FORMAT_ERROR, FaultEffect.ADD);
    assertThat(Wire.fields(answer(outcome))).containsOnlyKeys(11, 39, 70);
  }

  @Test
  void presenceIsCheckedBeforeTheNetworkCode() {
    SortedMap<Integer, String> fields = sample(Mti.NETWORK_REQUEST);
    fields.remove(7);
    fields.put(70, "001");

    assertAnswer(
        handle(Mti.NETWORK_REQUEST, fields),
        Mti.NETWORK_RESPONSE,
        ResponseCode.FORMAT_ERROR,
        FaultEffect.ADD);
  }

  @ParameterizedTest
  @CsvSource({
    "AUTHORIZATION_REQUEST, AUTHORIZATION_RESPONSE",
    "REVERSAL_REQUEST, REVERSAL_RESPONSE"
  })
  void validRequest_isAnsweredIssuerUnavailable(Mti request, Mti response) {
    Logs logs = Logs.of(AcquirerHandler.class);
    try (logs) {
      MessageHandler.Outcome outcome = handle(SampleMessages.of(request));

      assertAnswer(outcome, response, ResponseCode.ISSUER_UNAVAILABLE, FaultEffect.RESET);
      assertThat(answer(outcome).fields())
          .containsExactlyInAnyOrderElementsOf(union(response.echoedFields(), Field.RESPONSE_CODE))
          .doesNotContain(Field.PAN, Field.AUTHORIZATION_CODE);
      IsoMessage sent = SampleMessages.of(request);
      for (Field field : response.echoedFields()) {
        assertThat(answer(outcome).get(field)).isEqualTo(sent.get(field));
      }
      assertThat(logs.lines(Level.WARNING, "event=no_route conn=7 ")).hasSize(1);
    }
  }

  private static List<Field> union(Iterable<Field> fields, Field extra) {
    List<Field> all = new java.util.ArrayList<>();
    fields.forEach(all::add);
    all.add(extra);
    return all;
  }

  @Test
  void requestWithAMissingField_isAFormatError() {
    SortedMap<Integer, String> fields = sample(Mti.AUTHORIZATION_REQUEST);
    fields.remove(32);

    MessageHandler.Outcome outcome = handle(Mti.AUTHORIZATION_REQUEST, fields);

    assertAnswer(outcome, Mti.AUTHORIZATION_RESPONSE, ResponseCode.FORMAT_ERROR, FaultEffect.ADD);
    assertThat(answer(outcome).get(Field.ACQUIRER_ID)).isEmpty();
  }

  @Test
  void requestWithAMalformedField_isAFormatErrorThatLeavesItOut() {
    SortedMap<Integer, String> fields = sample(Mti.AUTHORIZATION_REQUEST);
    fields.put(4, "00000000012X");

    MessageHandler.Outcome outcome = handle(Mti.AUTHORIZATION_REQUEST, fields);

    assertAnswer(outcome, Mti.AUTHORIZATION_RESPONSE, ResponseCode.FORMAT_ERROR, FaultEffect.ADD);
    assertThat(answer(outcome).get(Field.AMOUNT)).isEmpty();
    assertThat(answer(outcome).get(Field.STAN)).contains("000001");
  }

  @Test
  void requestWithAForbiddenField_isAFormatErrorThatLeavesItOut() {
    SortedMap<Integer, String> fields = sample(Mti.AUTHORIZATION_REQUEST);
    fields.put(70, "301");

    MessageHandler.Outcome outcome = handle(Mti.AUTHORIZATION_REQUEST, fields);

    assertAnswer(outcome, Mti.AUTHORIZATION_RESPONSE, ResponseCode.FORMAT_ERROR, FaultEffect.ADD);
    assertThat(answer(outcome).get(Field.NETWORK_MANAGEMENT_CODE)).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = Mti.class,
      names = {"REVERSAL_ADVICE", "REVERSAL_ADVICE_REPEAT"})
  void adviceOnTheAcquirerPort_isAnInvalidTransaction(Mti advice) {
    assertAnswer(
        handle(SampleMessages.of(advice)),
        Mti.REVERSAL_ADVICE_RESPONSE,
        ResponseCode.INVALID_TRANSACTION,
        FaultEffect.ADD);
  }

  @Test
  void theMessageTypeIsCheckedBeforeTheFields() {
    SortedMap<Integer, String> fields = sample(Mti.REVERSAL_ADVICE);
    fields.put(4, "00000000012X");

    assertAnswer(
        handle(Mti.REVERSAL_ADVICE, fields),
        Mti.REVERSAL_ADVICE_RESPONSE,
        ResponseCode.INVALID_TRANSACTION,
        FaultEffect.ADD);
  }

  @Test
  void unreadableMessage_getsNoAnswer() {
    byte[] echo = IsoCodec.encode(SampleMessages.of(Mti.NETWORK_REQUEST));

    MessageHandler.Outcome outcome =
        handler.handle(CONNECTION, IsoCodec.decode(Arrays.copyOf(echo, echo.length + 5)));

    assertDropped(outcome, FaultEffect.ADD);
  }

  @ParameterizedTest
  @EnumSource(
      value = Mti.class,
      names = {
        "NETWORK_RESPONSE",
        "AUTHORIZATION_RESPONSE",
        "REVERSAL_RESPONSE",
        "REVERSAL_ADVICE_RESPONSE"
      })
  void invalidResponse_getsNoAnswer(Mti response) {
    SortedMap<Integer, String> fields = sample(response);
    fields.remove(39);

    assertDropped(handle(response, fields), FaultEffect.ADD);
  }

  @ParameterizedTest
  @EnumSource(
      value = Mti.class,
      names = {
        "NETWORK_RESPONSE",
        "AUTHORIZATION_RESPONSE",
        "REVERSAL_RESPONSE",
        "REVERSAL_ADVICE_RESPONSE"
      })
  void responseThatMatchesNothing_getsNoAnswerAndIsNotAFault(Mti response) {
    assertDropped(handle(SampleMessages.of(response)), FaultEffect.NONE);
  }

  @Test
  void noLogLineHoldsTheCardNumberOrBytesOfAnUnreadableMessage() {
    String card = SampleMessages.card().digits();
    Logger logger = Logger.getLogger(AcquirerHandler.class.getName());
    Level before = logger.getLevel();
    logger.setLevel(Level.ALL);
    Logs logs = Logs.of(AcquirerHandler.class);
    try (logs) {
      handle(SampleMessages.of(Mti.NETWORK_REQUEST));
      handle(SampleMessages.of(Mti.AUTHORIZATION_REQUEST));
      handle(SampleMessages.of(Mti.REVERSAL_ADVICE));
      SortedMap<Integer, String> shortened = sample(Mti.AUTHORIZATION_REQUEST);
      shortened.remove(32);
      handle(Mti.AUTHORIZATION_REQUEST, shortened);
      // A card number where it does not belong, and one that is one digit off its format.
      SortedMap<Integer, String> misplaced = sample(Mti.AUTHORIZATION_REQUEST);
      misplaced.put(2, card.substring(0, card.length() - 1) + "X");
      handle(Mti.AUTHORIZATION_REQUEST, misplaced);
      SortedMap<Integer, String> response = sample(Mti.AUTHORIZATION_RESPONSE);
      response.put(2, card);
      handle(Mti.AUTHORIZATION_RESPONSE, response);
      // Unreadable: the card number sits in an MTI the switch does not know, and after the end.
      handler.handle(
          CONNECTION, IsoCodec.decode(("9999" + "\0".repeat(8) + card).getBytes(US_ASCII)));
      byte[] request = IsoCodec.encode(SampleMessages.of(Mti.NETWORK_REQUEST));
      byte[] trailing = Arrays.copyOf(request, request.length + card.length());
      System.arraycopy(card.getBytes(US_ASCII), 0, trailing, request.length, card.length());
      handler.handle(CONNECTION, IsoCodec.decode(trailing));

      // Booleans, so that a failure can't print a line that holds the number.
      List<String> lines = logs.all();
      assertThat(lines.size()).as("lines logged").isEqualTo(8);
      assertThat(lines.stream().allMatch(line -> line.startsWith("event=")))
          .as("every line starts with its event")
          .isTrue();
      assertThat(lines.stream().allMatch(line -> line.contains(" conn=7 ")))
          .as("every line names the connection")
          .isTrue();
      assertThat(
              lines.stream()
                  .noneMatch(line ->
                      line.contains(card.substring(6, card.length() - 4))
                          || line.contains(card.substring(0, 12))))
          .as("no line holds card digits beyond the masked form")
          .isTrue();
    } finally {
      logger.setLevel(before);
    }
  }
}
