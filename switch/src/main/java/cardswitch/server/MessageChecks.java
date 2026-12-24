package cardswitch.server;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.Violation;
import cardswitch.server.MessageHandler.FaultEffect;
import cardswitch.server.MessageHandler.Outcome;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * What the acquirer port and the issuer links do alike with a message: the order of checks of
 * docs/design.md section 14, the echo and the refusals. Only a valid message that is none of these
 * goes on to the owner's own steps.
 *
 * <p>Log lines name single fields that passed their format rule, never a message or its bytes.
 */
final class MessageChecks {

  /** What the owner does with a valid message. Runs on the connection's reader thread. */
  @FunctionalInterface
  interface Step {
    Outcome handle(long connectionId, IsoMessage message);
  }

  /** The value of field 70 that makes an 0800 an echo test. */
  static final String ECHO_TEST = "301";

  private final System.Logger log;
  private final Map<Mti, Step> requests;
  private final Step onResponse;

  /**
   * @param log the owner's logger
   * @param requests the types accepted besides the 0800; any other request gets a 12
   * @param onResponse takes a valid response. A response is never answered, or two peers could
   *     answer each other for ever
   */
  MessageChecks(System.Logger log, Map<Mti, Step> requests, Step onResponse) {
    this.log = log;
    this.requests = Map.copyOf(requests);
    this.onResponse = onResponse;
  }

  Outcome handle(long connectionId, DecodeResult message) {
    return switch (message) {
      case DecodeResult.Unreadable unreadable -> drop(connectionId, unreadable);
      case DecodeResult.Valid(IsoMessage received) -> decide(connectionId, received, List.of());
      case DecodeResult.Invalid(IsoMessage validFields, List<Violation> violations) ->
          decide(connectionId, validFields, violations);
    };
  }

  /** Drops a valid response to nothing. A late answer is normal, so it is not a fault. */
  static Outcome unmatched(System.Logger log, long connectionId, IsoMessage response) {
    log.log(WARNING, line("unmatched_response", connectionId, response));
    return Outcome.noAnswer(FaultEffect.NONE);
  }

  /** The response to a request: the code, and those fields to echo that the request has. */
  static IsoMessage reply(IsoMessage request, ResponseCode code) {
    return reply(request, code, Optional.empty());
  }

  /**
   * @param authCode field 38, which an approval of an authorization needs and nothing else may have
   */
  static IsoMessage reply(IsoMessage request, ResponseCode code, Optional<String> authCode) {
    Mti type = request.mti().response().orElseThrow();
    IsoMessage.Builder reply = IsoMessage.builder(type).responseCode(code);
    authCode.ifPresent(value -> reply.set(Field.AUTHORIZATION_CODE, value));
    for (Field field : type.echoedFields()) {
      request.get(field).ifPresent(value -> reply.set(field, value));
    }
    return reply.build();
  }

  static String line(String event, long connectionId, IsoMessage message) {
    return "event="
        + event
        + " conn="
        + connectionId
        + " mti="
        + message.mti().code()
        + message.get(Field.STAN).map(stan -> " stan=" + stan).orElse("");
  }

  private Outcome drop(long connectionId, DecodeResult.Unreadable unreadable) {
    log.log(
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
  private Outcome decide(long connectionId, IsoMessage received, List<Violation> violations) {
    if (received.mti().response().isEmpty()) {
      return violations.isEmpty()
          ? onResponse.handle(connectionId, received)
          : invalidResponse(connectionId, received, violations);
    }
    boolean echo = received.mti() == Mti.NETWORK_REQUEST;
    if (!echo && !requests.containsKey(received.mti())) {
      return refuse(
          connectionId, received, ResponseCode.INVALID_TRANSACTION, "reason=mti_not_accepted");
    }
    if (!violations.isEmpty()) {
      return refuse(
          connectionId, received, ResponseCode.FORMAT_ERROR, "violations=" + describe(violations));
    }
    return echo
        ? echo(connectionId, received)
        : requests.get(received.mti()).handle(connectionId, received);
  }

  private Outcome echo(long connectionId, IsoMessage request) {
    if (!request.get(Field.NETWORK_MANAGEMENT_CODE).orElseThrow().equals(ECHO_TEST)) {
      return refuse(connectionId, request, ResponseCode.INVALID_TRANSACTION, "reason=network_code");
    }
    log.log(DEBUG, line("echo", connectionId, request));
    return Outcome.answer(reply(request, ResponseCode.APPROVED), FaultEffect.RESET);
  }

  private Outcome invalidResponse(
      long connectionId, IsoMessage response, List<Violation> violations) {
    log.log(
        WARNING,
        line("invalid_response", connectionId, response) + " violations=" + describe(violations));
    return Outcome.noAnswer(FaultEffect.ADD);
  }

  /**
   * Answers a request that is at fault, and counts it.
   *
   * @param why goes to the log, so never a value of the message
   */
  Outcome refuse(long connectionId, IsoMessage request, ResponseCode code, String why) {
    log.log(
        WARNING, line("request_refused", connectionId, request) + " rc=" + code.code() + " " + why);
    return Outcome.answer(reply(request, code), FaultEffect.ADD);
  }

  private static String describe(List<Violation> violations) {
    return violations.stream()
        .map(violation -> violation.field().number() + ":" + violation.kind())
        .collect(Collectors.joining(","));
  }
}
