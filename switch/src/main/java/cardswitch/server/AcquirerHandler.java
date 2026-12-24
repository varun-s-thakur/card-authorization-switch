package cardswitch.server;

import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.ResponseCode;
import java.util.Map;

/**
 * Answers what arrives on the acquirer port: the checks of {@link MessageChecks} and, while there
 * are no issuers, the milestone 1 answers of docs/design.md section 10. It holds no state and never
 * blocks, so it can run on every connection's reader thread.
 */
public final class AcquirerHandler implements MessageHandler {

  private static final System.Logger LOG = System.getLogger(AcquirerHandler.class.getName());

  // The switch sends no requests on this port yet, so a valid response matches nothing.
  private final MessageChecks checks =
      new MessageChecks(
          LOG,
          Map.of(
              Mti.AUTHORIZATION_REQUEST, AcquirerHandler::noRoute,
              Mti.REVERSAL_REQUEST, AcquirerHandler::noRoute),
          (id, response) -> MessageChecks.unmatched(LOG, id, response));

  @Override
  public Outcome handle(long connectionId, DecodeResult message) {
    return checks.handle(connectionId, message);
  }

  /** No issuers yet, so the request never leaves the switch: nothing to reverse. */
  private static Outcome noRoute(long connectionId, IsoMessage request) {
    LOG.log(WARNING, MessageChecks.line("no_route", connectionId, request));
    return Outcome.answer(
        MessageChecks.reply(request, ResponseCode.ISSUER_UNAVAILABLE), FaultEffect.RESET);
  }
}
