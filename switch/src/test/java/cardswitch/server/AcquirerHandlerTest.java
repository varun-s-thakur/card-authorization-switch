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
import cardswitch.iso.card.TestCards;
import cardswitch.server.MessageHandler.FaultEffect;
import cardswitch.server.journal.IdempotencyKey;
import cardswitch.server.journal.Reversal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.SortedMap;
import java.util.SplittableRandom;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class AcquirerHandlerTest {

  private static final long CONNECTION = 7;
  private static final long CARD_SEED = 7;

  /** The day after the samples were sent. */
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-24T10:00:00Z"), ZoneOffset.UTC);

  private final List<Instant> authorized = new ArrayList<>();
  private final List<Reversal> reversed = new ArrayList<>();
  private final IsoMessage decision =
      MessageChecks.reply(
          SampleMessages.of(Mti.AUTHORIZATION_REQUEST), ResponseCode.INSUFFICIENT_FUNDS);
  private final IsoMessage takenOver =
      MessageChecks.reply(SampleMessages.of(Mti.REVERSAL_REQUEST), ResponseCode.APPROVED);
  private final AcquirerHandler handler =
      new AcquirerHandler(
          CLOCK,
          (connection, request, transmittedAt) -> {
            assertThat(connection).isEqualTo(CONNECTION);
            assertThat(request.mti()).isEqualTo(Mti.AUTHORIZATION_REQUEST);
            authorized.add(transmittedAt);
            return Optional.of(decision);
          },
          (connection, request, reversal) -> {
            assertThat(connection).isEqualTo(CONNECTION);
            assertThat(request.mti()).isEqualTo(Mti.REVERSAL_REQUEST);
            reversed.add(reversal);
            return Optional.of(takenOver);
          });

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
    IsoMessage answer = TestMessages.answerOf(outcome).orElseThrow();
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
    assertThat(TestMessages.answerOf(outcome)).isEmpty();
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

  @Test
  void validAuthorization_isDecidedLater_withTheYearOfItsField7() throws Exception {
    MessageHandler.Outcome outcome = handle(SampleMessages.of(Mti.AUTHORIZATION_REQUEST));

    assertThat(authorized).as("decided on the reader thread").isEmpty();
    assertThat(outcome.effect()).isEqualTo(FaultEffect.RESET);
    assertThat(((MessageHandler.Outcome.Later) outcome).work().run()).contains(decision);
    assertThat(authorized).containsExactly(Instant.parse("2026-12-23T09:38:17Z"));
  }

  @Test
  void authorizationWhoseField7FitsNoYear_isAFormatError() {
    SortedMap<Integer, String> fields = sample(Mti.AUTHORIZATION_REQUEST);
    // None of 2025, 2026 and 2027 is a leap year.
    fields.put(7, "0229093817");

    assertRefused(fields, "reason=no_year_for_field_7");
  }

  @ParameterizedTest
  @CsvSource({"37, 12", "42, 12", "42, 15"})
  void authorizationThatRepeatsItsCardNumberInAFreeField_isAFormatError(int field, int length) {
    SortedMap<Integer, String> fields = sample(Mti.AUTHORIZATION_REQUEST);
    String card = TestCards.generate("999999", length, new SplittableRandom(CARD_SEED)).digits();
    fields.put(2, card);
    fields.put(field, " ".repeat(field == 42 ? 15 - length : 0) + card);

    assertRefused(fields, "reason=card_number_in_field");
  }

  private void assertRefused(SortedMap<Integer, String> fields, String reason) {
    assertRefused(Mti.AUTHORIZATION_REQUEST, fields, reason);
  }

  private void assertRefused(Mti mti, SortedMap<Integer, String> fields, String reason) {
    try (Logs logs = Logs.of(AcquirerHandler.class)) {
      MessageHandler.Outcome outcome = handle(mti, fields);

      assertAnswer(
          outcome, mti.response().orElseThrow(), ResponseCode.FORMAT_ERROR, FaultEffect.ADD);
      assertThat(logs.all())
          .containsExactly(
              "event=request_refused conn=7 mti=" + mti.code() + " stan=000001 rc=30 " + reason);
    }
    assertThat(authorized).isEmpty();
    assertThat(reversed).isEmpty();
  }

  /** Field 90 names the 0100 by its own number and time, and fills the acquirer ID with zeros. */
  @Test
  void validReversal_isTakenOverLater_withItsKeyAndThatOfTheOriginal() throws Exception {
    SortedMap<Integer, String> fields = sample(Mti.REVERSAL_REQUEST);
    fields.put(7, "1224095959");
    fields.put(11, "000077");

    MessageHandler.Outcome outcome = handle(Mti.REVERSAL_REQUEST, fields);

    assertThat(reversed).as("stored on the reader thread").isEmpty();
    assertThat(outcome.effect()).isEqualTo(FaultEffect.RESET);
    assertThat(((MessageHandler.Outcome.Later) outcome).work().run()).contains(takenOver);
    assertThat(reversed)
        .containsExactly(
            new Reversal(
                new IdempotencyKey("123456", "000077", Instant.parse("2026-12-24T09:59:59Z")),
                new IdempotencyKey("123456", "000001", Instant.parse("2026-12-23T09:38:17Z"))));
  }

  @Test
  void reversalWhoseField7FitsNoYear_isAFormatError() {
    SortedMap<Integer, String> fields = sample(Mti.REVERSAL_REQUEST);
    fields.put(7, "0229093817");

    assertRefused(Mti.REVERSAL_REQUEST, fields, "reason=no_year_for_field_7");
  }

  @Test
  void reversalWhoseField90FitsNoYear_isAFormatError() {
    SortedMap<Integer, String> fields = sample(Mti.REVERSAL_REQUEST);
    fields.put(90, "0100" + "000001" + "0229093817" + "00000123456" + "0".repeat(11));

    assertRefused(Mti.REVERSAL_REQUEST, fields, "reason=no_year_for_field_90");
  }

  @Test
  void reversalOfAnotherAcquirersRequest_isAFormatError() {
    SortedMap<Integer, String> fields = sample(Mti.REVERSAL_REQUEST);
    fields.put(90, "0100" + "000001" + "1223093817" + "00000123457" + "0".repeat(11));

    assertRefused(Mti.REVERSAL_REQUEST, fields, "reason=other_acquirer_in_field_90");
  }

  @ParameterizedTest
  @CsvSource({"37, 12", "42, 12", "42, 15"})
  void reversalThatRepeatsItsCardNumberInAFreeField_isAFormatError(int field, int length) {
    SortedMap<Integer, String> fields = sample(Mti.REVERSAL_REQUEST);
    String card = TestCards.generate("999999", length, new SplittableRandom(CARD_SEED)).digits();
    fields.put(2, card);
    fields.put(field, " ".repeat(field == 42 ? 15 - length : 0) + card);

    assertRefused(Mti.REVERSAL_REQUEST, fields, "reason=card_number_in_field");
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
      SortedMap<Integer, String> notItsOwn = sample(Mti.REVERSAL_REQUEST);
      notItsOwn.put(32, "654321");
      handle(Mti.REVERSAL_REQUEST, notItsOwn);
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
