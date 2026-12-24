package cardswitch.server;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.Violation;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Answers what arrives on the acquirer port: the order of checks of docs/design.md section 14 and,
 * while there are no issuers, the milestone 1 answers of section 10. It holds no state and never
 * blocks, so it can run on every connection's reader thread.
 *
 * <p>Log lines name single fields that passed their format rule, never a message or its bytes.
 */
public final class AcquirerHandler implements MessageHandler {

  private static final System.Logger LOG = System.getLogger(AcquirerHandler.class.getName());

  private static final Set<Mti> ACCEPTED =
      Set.of(Mti.NETWORK_REQUEST, Mti.AUTHORIZATION_REQUEST, Mti.REVERSAL_REQUEST);

  /** The value of field 70 that makes an 0800 an echo test. */
  private static final String ECHO_TEST = "301";

  @Override
  public Outcome handle(long connectionId, DecodeResult message) {
    return switch (message) {
      case DecodeResult.Unreadable unreadable -> drop(connectionId, unreadable);
      case DecodeResult.Valid(IsoMessage received) -> decide(connectionId, received, List.of());
      case DecodeResult.Invalid(IsoMessage validFields, List<Violation> violations) ->
          decide(connectionId, validFields, violations);
    };
  }

  private static Outcome drop(long connectionId, DecodeResult.Unreadable unreadable) {
    LOG.log(
        WARNING,
        "event=unreadable_message conn="
            + connectionId
            + " fault="
            + unreadable.fault()
            + " field="
            + unreadable.field()
            + " offset="
            + unreadable.offset()
            + " length="
            + unreadable.length());
    return Outcome.noAnswer(FaultEffect.ADD);
  }

  /**
   * The order of the checks matters: the first that fails decides. The decoder does not know the
   * port, so the message type is checked here before the violations are looked at.
   */
  private static Outcome decide(
      long connectionId, IsoMessage received, List<Violation> violations) {
    if (received.mti().response().isEmpty()) {
      return unansweredResponse(connectionId, received, violations);
    }
    if (!ACCEPTED.contains(received.mti())) {
      return refuse(
          connectionId, received, ResponseCode.INVALID_TRANSACTION, "reason=mti_not_accepted");
    }
    if (!violations.isEmpty()) {
      return refuse(
          connectionId, received, ResponseCode.FORMAT_ERROR, "violations=" + describe(violations));
    }
    if (received.mti() == Mti.NETWORK_REQUEST) {
      return echo(connectionId, received);
    }
    // No issuers yet, so the request never leaves the switch: nothing to reverse.
    LOG.log(WARNING, line("no_route", connectionId, received));
    return Outcome.answer(reply(received, ResponseCode.ISSUER_UNAVAILABLE), FaultEffect.RESET);
  }

  private static Outcome echo(long connectionId, IsoMessage request) {
    if (!request.get(Field.NETWORK_MANAGEMENT_CODE).orElseThrow().equals(ECHO_TEST)) {
      return refuse(connectionId, request, ResponseCode.INVALID_TRANSACTION, "reason=network_code");
    }
    LOG.log(DEBUG, line("echo", connectionId, request));
    return Outcome.answer(reply(request, ResponseCode.APPROVED), FaultEffect.RESET);
  }

  /**
   * A response is never answered, or two peers could answer each other for ever. The switch sends
   * no requests on this port yet, so a valid one matches nothing.
   */
  private static Outcome unansweredResponse(
      long connectionId, IsoMessage response, List<Violation> violations) {
    if (violations.isEmpty()) {
      LOG.log(WARNING, line("unmatched_response", connectionId, response));
      return Outcome.noAnswer(FaultEffect.NONE);
    }
    LOG.log(
        WARNING,
        line("invalid_response", connectionId, response) + " violations=" + describe(violations));
    return Outcome.noAnswer(FaultEffect.ADD);
  }

  private static Outcome refuse(
      long connectionId, IsoMessage request, ResponseCode code, String why) {
    LOG.log(
        WARNING, line("request_refused", connectionId, request) + " rc=" + code.code() + " " + why);
    return Outcome.answer(reply(request, code), FaultEffect.ADD);
  }

  /** The response to a request: the code, and those fields to echo that the request has. */
  private static IsoMessage reply(IsoMessage request, ResponseCode code) {
    Mti type = request.mti().response().orElseThrow();
    IsoMessage.Builder reply = IsoMessage.builder(type).responseCode(code);
    for (Field field : type.echoedFields()) {
      request.get(field).ifPresent(value -> reply.set(field, value));
    }
    return reply.build();
  }

  private static String line(String event, long connectionId, IsoMessage message) {
    return "event="
        + event
        + " conn="
        + connectionId
        + " mti="
        + message.mti().code()
        + message.get(Field.STAN).map(stan -> " stan=" + stan).orElse("");
  }

  private static String describe(List<Violation> violations) {
    return violations.stream()
        .map(violation -> violation.field().number() + ":" + violation.kind())
        .collect(Collectors.joining(","));
  }
}
