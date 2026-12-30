package cardswitch.server;

import static cardswitch.server.Authorizations.answerTo;
import static cardswitch.server.Authorizations.request;
import static cardswitch.server.Authorizations.with;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.iso.Field;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.SampleMessages;
import cardswitch.iso.Wire;
import cardswitch.server.Connection.SendResult;
import cardswitch.server.MessageHandler.FaultEffect;
import cardswitch.server.MessageHandler.Outcome;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SortedMap;
import java.util.logging.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class IssuerHandlerTest {

  private static final long CONNECTION = 7;

  private final InFlight.Requests requests =
      TestLinks.proven(TestLinks.inFlight(256).newConnection());
  private final IssuerHandler handler = new IssuerHandler(requests);
  private final Logs logs = Logs.of(IssuerHandler.class);

  @AfterEach
  void stopListening() {
    logs.close();
  }

  private Outcome handle(IsoMessage message) {
    return handler.handle(CONNECTION, IsoCodec.decode(IsoCodec.encode(message)));
  }

  /** What the handler does with these messages while request 1 waits for its answer. */
  private List<Outcome> whileRequest1Waits(IsoMessage... arriving) throws InterruptedException {
    List<Outcome> outcomes = new ArrayList<>();
    try (InFlight.Place place =
        requests
            .tryAcquire(_ -> {
              for (IsoMessage message : arriving) {
                outcomes.add(handle(message));
              }
              return SendResult.MAYBE_SENT;
            })
            .orElseThrow()) {
      var _ = place.exchange(request(1), Duration.ofMillis(1));
    }
    return outcomes;
  }

  @Test
  void matchingAnswer_startsTheFaultCountAgain() throws Exception {
    assertThat(whileRequest1Waits(answerTo(request(1))))
        .containsExactly(Outcome.noAnswer(FaultEffect.RESET));
  }

  @Test
  void answerToNothing_isDroppedAndIsNotAFault() {
    assertThat(handle(answerTo(request(1)))).isEqualTo(Outcome.noAnswer(FaultEffect.NONE));

    assertThat(logs.lines(Level.WARNING, "event=unmatched_response conn=7 mti=0110 stan=000001"))
        .hasSize(1);
  }

  @Test
  void answerWithADifferentField_isAFaultThatNamesTheFieldAndNotItsValue() throws Exception {
    IsoMessage wrong =
        with(with(answerTo(request(1)), Field.TERMINAL_ID, "TERM0002"), Field.CURRENCY, "978");

    assertThat(whileRequest1Waits(wrong)).containsExactly(Outcome.noAnswer(FaultEffect.ADD));

    assertThat(logs.all())
        .containsExactly("event=mismatched_response conn=7 mti=0110 stan=000001 fields=41,49");
  }

  @Test
  void answerToTheSwitchsEcho_startsTheFaultCountAgain() {
    requests.expectAnswerTo(TestMessages.request(1));

    assertThat(handle(answerTo(TestMessages.request(1))))
        .isEqualTo(Outcome.noAnswer(FaultEffect.RESET));
  }

  @Test
  void invalidResponse_isAFaultAndIsNotMatched() throws Exception {
    SortedMap<Integer, String> fields = Wire.fields(answerTo(request(1)));
    fields.remove(39);
    byte[] invalid = Wire.message("0110", fields);

    assertThat(handler.handle(CONNECTION, IsoCodec.decode(invalid)))
        .isEqualTo(Outcome.noAnswer(FaultEffect.ADD));
    assertThat(logs.lines(Level.WARNING, "event=invalid_response conn=7 ")).hasSize(1);
  }

  @Test
  void unreadableMessage_isAFault() {
    byte[] echo = IsoCodec.encode(TestMessages.request(1));

    assertThat(handler.handle(CONNECTION, IsoCodec.decode(Arrays.copyOf(echo, echo.length + 5))))
        .isEqualTo(Outcome.noAnswer(FaultEffect.ADD));
  }

  @Test
  void echoFromTheIssuer_isAnswered() {
    Outcome outcome = handle(TestMessages.request(5));

    assertThat(outcome.effect()).isEqualTo(FaultEffect.RESET);
    assertThat(TestMessages.answerOf(outcome)).contains(answerTo(TestMessages.request(5)));
  }

  @ParameterizedTest
  @EnumSource(
      value = Mti.class,
      names = {
        "AUTHORIZATION_REQUEST",
        "REVERSAL_REQUEST",
        "REVERSAL_ADVICE",
        "REVERSAL_ADVICE_REPEAT"
      })
  void anyOtherRequestFromTheIssuer_isAnInvalidTransaction(Mti type) {
    Outcome outcome = handle(SampleMessages.of(type));

    assertThat(outcome.effect()).isEqualTo(FaultEffect.ADD);
    assertThat(TestMessages.answerOf(outcome).flatMap(IsoMessage::responseCode))
        .contains(ResponseCode.INVALID_TRANSACTION);
  }
}
