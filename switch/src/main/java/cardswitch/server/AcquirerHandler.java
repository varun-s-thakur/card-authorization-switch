package cardswitch.server;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.server.journal.IdempotencyKey;
import cardswitch.server.journal.Reversal;
import cardswitch.server.journal.TransmissionTime;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * What arrives on the acquirer port, on the connection's reader thread: the checks of {@link
 * MessageChecks} and those of a valid {@code 0100} or {@code 0400} that need nothing but the
 * message. The rest can wait for an issuer or the database, so it is left for a thread of its own
 * (docs/design.md section 27). It holds no state and never blocks.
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

  /** Takes over a valid reversal request. */
  @FunctionalInterface
  public interface Reverser {

    /**
     * Blocks until the reversal is stored, or is given up: a try that starts later than {@link
     * ReversalHandler#TIME_FOR_ROUNDS} is not made, and each database call has the limits of {@link
     * cardswitch.server.journal.DatabaseConfig}.
     *
     * @param connectionId the {@code conn} of the acquirer's connection
     * @param request a valid {@code 0400}
     * @param reversal its key and that of the {@code 0100} it undoes
     * @return the {@code 0410}, or empty if nothing may be sent
     */
    Optional<IsoMessage> reverse(long connectionId, IsoMessage request, Reversal reversal);
  }

  // Field 90: 4 digits of type, 6 of field 11, 10 of field 7, 11 of field 32, 11 of field 33. The
  // decoder has checked that the type is 0100 and that each part is what it should be.
  private static final int ORIGINAL_STAN_AT = 4;
  private static final int ORIGINAL_TIME_AT = 10;
  private static final int ORIGINAL_ACQUIRER_AT = 20;
  private static final int ORIGINAL_FORWARDER_AT = 31;

  private static final System.Logger LOG = System.getLogger(AcquirerHandler.class.getName());

  private final Clock clock;
  private final Authorizer authorizer;
  private final Reverser reverser;

  // The switch sends no requests on this port, so a valid response matches nothing.
  private final MessageChecks checks =
      new MessageChecks(
          LOG,
          Map.of(
              Mti.AUTHORIZATION_REQUEST, this::authorization,
              Mti.REVERSAL_REQUEST, this::reversal),
          (id, response) -> MessageChecks.unmatched(LOG, id, response));

  /**
   * @param clock gives the year that field 7 and the time in field 90 lack
   */
  public AcquirerHandler(Clock clock, Authorizer authorizer, Reverser reverser) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.authorizer = Objects.requireNonNull(authorizer, "authorizer");
    this.reverser = Objects.requireNonNull(reverser, "reverser");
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
      return refuse(connectionId, request, "reason=no_year_for_field_7");
    }
    if (repeatsItsCard(request)) {
      return refuse(connectionId, request, "reason=card_number_in_field");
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

  /**
   * None of the faults is stored. Without its two keys an {@code 0400} names nothing, the request
   * of another acquirer is none of its business, and a card number must not get into the journal.
   */
  private Outcome reversal(long connectionId, IsoMessage request) {
    Instant now = clock.instant();
    String original = request.get(Field.ORIGINAL_DATA_ELEMENTS).orElseThrow();
    Optional<Instant> transmittedAt =
        TransmissionTime.resolve(request.get(Field.TRANSMISSION_DATE_TIME).orElseThrow(), now);
    if (transmittedAt.isEmpty()) {
      return refuse(connectionId, request, "reason=no_year_for_field_7");
    }
    Optional<Instant> originalTransmittedAt =
        TransmissionTime.resolve(original.substring(ORIGINAL_TIME_AT, ORIGINAL_ACQUIRER_AT), now);
    if (originalTransmittedAt.isEmpty()) {
      return refuse(connectionId, request, "reason=no_year_for_field_90");
    }
    IdempotencyKey key =
        new IdempotencyKey(
            request.get(Field.ACQUIRER_ID).orElseThrow(),
            request.get(Field.STAN).orElseThrow(),
            transmittedAt.get());
    IdempotencyKey originalKey =
        new IdempotencyKey(
            original.substring(ORIGINAL_ACQUIRER_AT, ORIGINAL_FORWARDER_AT),
            original.substring(ORIGINAL_STAN_AT, ORIGINAL_TIME_AT),
            originalTransmittedAt.get());
    // Nobody reverses what another acquirer has asked for.
    if (!key.acquirerId().equals(originalKey.acquirerId())) {
      return refuse(connectionId, request, "reason=other_acquirer_in_field_90");
    }
    if (repeatsItsCard(request)) {
      return refuse(connectionId, request, "reason=card_number_in_field");
    }
    Reversal reversal = new Reversal(key, originalKey);
    return Outcome.later(
        () -> reverser.reverse(connectionId, request, reversal), FaultEffect.RESET);
  }

  private Outcome refuse(long connectionId, IsoMessage request, String why) {
    return checks.refuse(connectionId, request, ResponseCode.FORMAT_ERROR, why);
  }
}
