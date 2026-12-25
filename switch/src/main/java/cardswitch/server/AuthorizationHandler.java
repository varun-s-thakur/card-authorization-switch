package cardswitch.server;

import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.Luhn;
import cardswitch.server.InFlight.Place;
import cardswitch.server.card.PanVault;
import cardswitch.server.journal.Authorization;
import cardswitch.server.journal.ChangeResult;
import cardswitch.server.journal.IdempotencyKey;
import cardswitch.server.journal.InsertResult;
import cardswitch.server.journal.Journal;
import cardswitch.server.journal.JournalState;
import cardswitch.server.journal.ReversalReason;
import cardswitch.server.journal.TransmissionTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * Takes one authorization from the card number to the answer (docs/design.md sections 21 and 27).
 *
 * <p>Two rules decide what every step does. A message goes out only after the commit that it
 * reflects. After a commit that failed, or whose outcome is unknown, nothing goes out at all. Both
 * are why a step returns an answer only from the branch of its result that says "committed".
 *
 * <p>A request that may have left the switch and got no usable answer ends with {@code 68}, and the
 * commit before it also queues the reversal (section 30).
 *
 * <p>Holds no state of its own, so one serves all connections.
 */
final class AuthorizationHandler implements AcquirerHandler.Authorizer {

  /** Finds the issuer of a card. Never blocks. */
  @FunctionalInterface
  interface Routes {
    Optional<String> issuerFor(Pan pan);
  }

  /** Takes a place in flight at an issuer. Never blocks. */
  @FunctionalInterface
  interface Links {
    /** Empty if the issuer has no link, the link is down or no place is free. */
    Optional<Place> tryAcquire(String issuerId);
  }

  /** The switch's own message, as the journal knows it. */
  private record Forwarded(long id, IsoMessage message) {}

  private static final System.Logger LOG = System.getLogger(AuthorizationHandler.class.getName());

  private final Routes routes;
  private final Links links;
  private final Journal journal;
  private final PanVault vault;
  private final Clock clock;
  private final Duration answerTimeout;

  /**
   * @param answerTimeout how long an issuer has for its answer, from the send
   */
  AuthorizationHandler(
      Routes routes,
      Links links,
      Journal journal,
      PanVault vault,
      Clock clock,
      Duration answerTimeout) {
    this.routes = routes;
    this.links = links;
    this.journal = journal;
    this.vault = vault;
    this.clock = clock;
    this.answerTimeout = answerTimeout;
  }

  /**
   * {@inheritDoc}
   *
   * <p>The issuer, its link and the place are looked at before the insert, so that the row starts
   * in the right state.
   */
  @Override
  public Optional<IsoMessage> authorize(
      long connectionId, IsoMessage request, Instant transmittedAt) throws InterruptedException {
    Pan card = request.pan().orElseThrow();
    Authorization stored = toStore(request, card, transmittedAt);
    if (!Luhn.isValid(card.digits())) {
      LOG.log(WARNING, MessageChecks.line("invalid_card_number", connectionId, request));
      return refuse(
          connectionId, request, stored, Optional.empty(), ResponseCode.INVALID_CARD_NUMBER);
    }
    Optional<String> issuer = routes.issuerFor(card);
    if (issuer.isEmpty()) {
      LOG.log(WARNING, MessageChecks.line("no_route", connectionId, request));
      return refuse(connectionId, request, stored, issuer, ResponseCode.ISSUER_UNAVAILABLE);
    }
    Optional<Place> free = links.tryAcquire(issuer.get());
    if (free.isEmpty()) {
      LOG.log(
          WARNING,
          MessageChecks.line("issuer_unavailable", connectionId, request)
              + " issuer="
              + issuer.get());
      return refuse(connectionId, request, stored, issuer, ResponseCode.ISSUER_UNAVAILABLE);
    }
    // Given back on every way out, an interrupt included.
    try (Place place = free.get()) {
      return forward(connectionId, request, stored, issuer.get(), place);
    }
  }

  /** The switch answers by itself. The issuer never gets the request. */
  private Optional<IsoMessage> refuse(
      long connectionId,
      IsoMessage request,
      Authorization stored,
      Optional<String> issuer,
      ResponseCode code) {
    return switch (journal.insertRefused(stored, issuer, code)) {
      case InsertResult.Inserted _ -> Optional.of(MessageChecks.reply(request, code));
      case InsertResult.Duplicate _ -> duplicate(connectionId, request);
      case InsertResult.Failed _ -> Optional.empty();
    };
  }

  private Optional<IsoMessage> forward(
      long connectionId, IsoMessage request, Authorization stored, String issuer, Place place)
      throws InterruptedException {
    // Field 7 has no fractions, and the journal keeps exactly what is sent.
    Instant sentAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
    return switch (journal.insertForwarded(stored, issuer, sentAt)) {
      case InsertResult.Inserted(long id, Optional<String> stan) -> {
        IsoMessage message =
            toIssuer(request, stan.orElseThrow(), sentAt, stored.key().acquirerId());
        yield exchange(connectionId, request, new Forwarded(id, message), place);
      }
      case InsertResult.Duplicate _ -> duplicate(connectionId, request);
      case InsertResult.Failed _ -> Optional.empty();
    };
  }

  /** The row says FORWARDED by now, which stays true if anything here ends in an exception. */
  private Optional<IsoMessage> exchange(
      long connectionId, IsoMessage request, Forwarded forwarded, Place place)
      throws InterruptedException {
    IssuerReply reply;
    try {
      reply = place.exchange(forwarded.message(), answerTimeout);
    } catch (InterruptedException e) {
      LOG.log(WARNING, unanswered("authorization_interrupted", connectionId, request, forwarded));
      throw e;
    }
    return switch (reply) {
      case IssuerReply.Answered(IsoMessage answer) ->
          answered(connectionId, request, forwarded, answer);
      case IssuerReply.NotSent _ -> notSent(request, forwarded, ResponseCode.ISSUER_UNAVAILABLE);
      case IssuerReply.StanInUse _ -> notSent(request, forwarded, ResponseCode.SYSTEM_ERROR);
      case IssuerReply.NoAnswer(IssuerReply.Reason reason) ->
          switch (reason) {
            case TIMEOUT -> {
              LOG.log(WARNING, unanswered("issuer_timeout", connectionId, request, forwarded));
              yield timedOut(request, forwarded, ReversalReason.TIMEOUT);
            }
            case LINK_LOST -> {
              LOG.log(WARNING, unanswered("issuer_link_lost", connectionId, request, forwarded));
              yield timedOut(request, forwarded, ReversalReason.LINK_LOST);
            }
          };
    };
  }

  private Optional<IsoMessage> answered(
      long connectionId, IsoMessage request, Forwarded forwarded, IsoMessage answer) {
    ResponseCode code = answer.responseCode().orElseThrow();
    if (!saysWhatBecameOfTheRequest(code)) {
      LOG.log(
          WARNING,
          unanswered("unusable_answer", connectionId, request, forwarded) + " rc=" + code.code());
      return timedOut(request, forwarded, ReversalReason.UNUSABLE_ANSWER);
    }
    return decided(request, forwarded, code, answer.get(Field.AUTHORIZATION_CODE));
  }

  /**
   * With {@code 68} the issuer itself does not know. With {@code 94} it has seen the request
   * before, although the switch sends each one once. Either way it may hold the money.
   */
  private static boolean saysWhatBecameOfTheRequest(ResponseCode code) {
    return code != ResponseCode.RESPONSE_RECEIVED_LATE && code != ResponseCode.DUPLICATE;
  }

  /** The {@code 68} promises a reversal, so it goes out only with the advice in the database. */
  private Optional<IsoMessage> timedOut(
      IsoMessage request, Forwarded forwarded, ReversalReason reason) {
    return answerIfCommitted(
        journal.timeOut(forwarded.id(), reason),
        MessageChecks.reply(request, ResponseCode.RESPONSE_RECEIVED_LATE));
  }

  private Optional<IsoMessage> decided(
      IsoMessage request, Forwarded forwarded, ResponseCode code, Optional<String> authCode) {
    JournalState state =
        code == ResponseCode.APPROVED ? JournalState.APPROVED : JournalState.DECLINED;
    return change(request, forwarded, state, code, authCode);
  }

  /** Certain: the request never left the switch, so there is nothing to reverse. */
  private Optional<IsoMessage> notSent(IsoMessage request, Forwarded forwarded, ResponseCode code) {
    return change(request, forwarded, JournalState.REFUSED, code, Optional.empty());
  }

  private Optional<IsoMessage> change(
      IsoMessage request,
      Forwarded forwarded,
      JournalState to,
      ResponseCode code,
      Optional<String> authCode) {
    return answerIfCommitted(
        journal.change(forwarded.id(), JournalState.FORWARDED, to, code, authCode),
        MessageChecks.reply(request, code, authCode));
  }

  /** The answer to the acquirer, if the new state is committed. */
  private static Optional<IsoMessage> answerIfCommitted(ChangeResult result, IsoMessage answer) {
    return switch (result) {
      case ChangeResult.Changed _ -> Optional.of(answer);
      case ChangeResult.LostRace _, ChangeResult.Failed _ -> Optional.empty();
    };
  }

  /** The first copy is being worked on or has been answered. This one is never forwarded. */
  private static Optional<IsoMessage> duplicate(long connectionId, IsoMessage request) {
    LOG.log(WARNING, MessageChecks.line("duplicate_request", connectionId, request));
    return Optional.empty();
  }

  private static String unanswered(
      String event, long connectionId, IsoMessage request, Forwarded forwarded) {
    return MessageChecks.line(event, connectionId, request) + " id=" + forwarded.id();
  }

  private Authorization toStore(IsoMessage request, Pan card, Instant transmittedAt) {
    IdempotencyKey key =
        new IdempotencyKey(
            value(request, Field.ACQUIRER_ID), value(request, Field.STAN), transmittedAt);
    return new Authorization(
        key,
        vault.protect(card, key.panContext()),
        value(request, Field.PROCESSING_CODE),
        request.amount().orElseThrow(),
        value(request, Field.CURRENCY),
        value(request, Field.LOCAL_TIME),
        value(request, Field.LOCAL_DATE),
        value(request, Field.RETRIEVAL_REFERENCE),
        value(request, Field.TERMINAL_ID),
        value(request, Field.MERCHANT_ID));
  }

  /** The acquirer's fields, but the trace number, the time and the acquirer ID of the journal. */
  private static IsoMessage toIssuer(
      IsoMessage request, String stan, Instant sentAt, String acquirerId) {
    IsoMessage.Builder message =
        IsoMessage.builder(Mti.AUTHORIZATION_REQUEST).pan(request.pan().orElseThrow());
    for (Field field : request.fields()) {
      switch (field) {
        case PAN -> {} // Set above: it is not read like the others.
        case STAN -> message.set(field, stan);
        case TRANSMISSION_DATE_TIME -> message.set(field, TransmissionTime.format(sentAt));
        case ACQUIRER_ID -> message.set(field, acquirerId);
        default -> message.set(field, value(request, field));
      }
    }
    return message.build();
  }

  private static String value(IsoMessage request, Field field) {
    return request.get(field).orElseThrow();
  }
}
