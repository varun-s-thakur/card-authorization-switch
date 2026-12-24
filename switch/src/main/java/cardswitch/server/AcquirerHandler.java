package cardswitch.server;

import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.server.journal.TransmissionTime;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * What arrives on the acquirer port, on the connection's reader thread: the checks of {@link
 * MessageChecks} and those of a valid {@code 0100} that need nothing but the message. The rest of
 * an authorization can wait for an issuer, so it is left for a thread of its own (docs/design.md
 * section 27). It holds no state and never blocks.
 */
public final class AcquirerHandler implements MessageHandler {

  /** Decides a valid authorization request. */
  @FunctionalInterface
  public interface Authorizer {

    /**
     * Blocks until the request is decided, or is given up.
     *
     * @param connectionId the {@code conn} of the acquirer's connection
     * @param request a valid {@code 0100}
     * @param transmittedAt its field 7, with the year
     * @return the {@code 0110}, or empty if nothing may be sent
     * @throws InterruptedException at shutdown; nothing may be sent then
     */
    Optional<IsoMessage> authorize(long connectionId, IsoMessage request, Instant transmittedAt)
        throws InterruptedException;
  }

  private static final System.Logger LOG = System.getLogger(AcquirerHandler.class.getName());

  private final Clock clock;
  private final Authorizer authorizer;

  // The switch sends no requests on this port, so a valid response matches nothing.
  private final MessageChecks checks =
      new MessageChecks(
          LOG,
          Map.of(
              Mti.AUTHORIZATION_REQUEST, this::authorization,
              Mti.REVERSAL_REQUEST, AcquirerHandler::notForwarded),
          (id, response) -> MessageChecks.unmatched(LOG, id, response));

  /**
   * @param clock gives the year that field 7 lacks
   */
  public AcquirerHandler(Clock clock, Authorizer authorizer) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.authorizer = Objects.requireNonNull(authorizer, "authorizer");
  }

  @Override
  public Outcome handle(long connectionId, DecodeResult message) {
    return checks.handle(connectionId, message);
  }

  /** Neither of the two faults is stored: the first has no key, the second would store a card. */
  private Outcome authorization(long connectionId, IsoMessage request) {
    String field7 = request.get(Field.TRANSMISSION_DATE_TIME).orElseThrow();
    Optional<Instant> transmittedAt = TransmissionTime.resolve(field7, clock.instant());
    if (transmittedAt.isEmpty()) {
      return checks.refuse(
          connectionId, request, ResponseCode.FORMAT_ERROR, "reason=no_year_for_field_7");
    }
    if (repeatsItsCard(request)) {
      return checks.refuse(
          connectionId, request, ResponseCode.FORMAT_ERROR, "reason=card_number_in_field");
    }
    return Outcome.later(
        () -> authorizer.authorize(connectionId, request, transmittedAt.get()), FaultEffect.RESET);
  }

  /** The two fields that are stored as sent and have room for a card number. */
  private static boolean repeatsItsCard(IsoMessage request) {
    Pan card = request.pan().orElseThrow();
    return Stream.of(Field.RETRIEVAL_REFERENCE, Field.MERCHANT_ID)
        .anyMatch(field -> request.get(field).orElseThrow().contains(card.digits()));
  }

  /** It never left the switch and changed nothing, so 91 is true and there is nothing to store. */
  private static Outcome notForwarded(long connectionId, IsoMessage request) {
    LOG.log(WARNING, MessageChecks.line("reversal_not_forwarded", connectionId, request));
    return Outcome.answer(
        MessageChecks.reply(request, ResponseCode.ISSUER_UNAVAILABLE), FaultEffect.RESET);
  }
}
