package cardswitch.server;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Handles what arrives from an issuer on one connection (docs/design.md section 24): a response
 * goes to the request it answers, an echo is answered, any other request gets a 12. It never
 * blocks, so it runs on the connection's reader thread.
 */
final class IssuerHandler implements MessageHandler {

  private static final System.Logger LOG = System.getLogger(IssuerHandler.class.getName());

  private final InFlight.Requests requests;
  private final MessageChecks checks = new MessageChecks(LOG, Map.of(), this::response);

  IssuerHandler(InFlight.Requests requests) {
    this.requests = requests;
  }

  @Override
  public Outcome handle(long connectionId, DecodeResult message) {
    return checks.handle(connectionId, message);
  }

  private Outcome response(long connectionId, IsoMessage response) {
    return switch (requests.match(response)) {
      case InFlight.Match.Matched _ -> {
        LOG.log(DEBUG, MessageChecks.line("matched_response", connectionId, response));
        yield Outcome.noAnswer(FaultEffect.RESET);
      }
      case InFlight.Match.Unknown _ -> MessageChecks.unmatched(LOG, connectionId, response);
      case InFlight.Match.Mismatched(List<Field> fields) -> {
        LOG.log(
            WARNING,
            MessageChecks.line("mismatched_response", connectionId, response)
                + " fields="
                + fields.stream()
                    .map(field -> Integer.toString(field.number()))
                    .collect(Collectors.joining(",")));
        yield Outcome.noAnswer(FaultEffect.ADD);
      }
    };
  }
}
