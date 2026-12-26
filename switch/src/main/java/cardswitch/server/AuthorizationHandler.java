package cardswitch.server;

import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.iso.card.Luhn;
import cardswitch.server.InFlight.Place;
import cardswitch.server.RequestsInHand.Content;
import cardswitch.server.RequestsInHand.Entered;
import cardswitch.server.RequestsInHand.Settled;
import cardswitch.server.card.PanVault;
import cardswitch.server.journal.Authorization;
import cardswitch.server.journal.ChangeResult;
import cardswitch.server.journal.FindResult;
import cardswitch.server.journal.IdempotencyKey;
import cardswitch.server.journal.InsertResult;
import cardswitch.server.journal.Journal;
import cardswitch.server.journal.JournalState;
import cardswitch.server.journal.ReversalReason;
import cardswitch.server.journal.StoredAuthorization;
import cardswitch.server.journal.TransmissionTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * Takes one authorization from the card number to the answer (docs/design.md sections 21, 27 and
 * 33).
 *
 * <p>Two rules decide what every step does. A message goes out only after the commit that it
 * reflects. After a commit that failed, or whose outcome is unknown, nothing goes out at all. Both
 * are why a step returns an answer only from the branch of its result that says "committed".
 *
 * <p>A request that may have left the switch and got no usable answer ends with {@code 68}, and the
 * commit before it also queues the reversal (section 30).
 *
 * <p>A copy of a request is never forwarded. It gets the answer of the first: while that one is
 * being worked on from {@link RequestsInHand}, and after that from the journal.
 *
 * <p>One serves all connections.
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

  /** What became of a request that was tried as a new one. */
  private sealed interface Attempt {

    /** Committed, so the acquirer may be told. */
    record Decided(ResponseCode code, Optional<String> authCode) implements Attempt {}

    /** A commit failed or lost a race. Nobody may be told anything. */
    record SendNothing() implements Attempt {}

    /** The journal already has a request with this key. */
    record StoredBefore() implements Attempt {}
  }

  private static final System.Logger LOG = System.getLogger(AuthorizationHandler.class.getName());

  private final Routes routes;
  private final Links links;
  private final Journal journal;
  private final PanVault vault;
  private final RequestsInHand inHand;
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
      RequestsInHand inHand,
      Clock clock,
      Duration answerTimeout) {
    this.routes = routes;
    this.links = links;
    this.journal = journal;
    this.vault = vault;
    this.inHand = inHand;
    this.clock = clock;
    this.answerTimeout = answerTimeout;
  }

  @Override
  public Optional<IsoMessage> authorize(
      long connectionId, IsoMessage request, Instant transmittedAt) throws InterruptedException {
    IdempotencyKey key =
        new IdempotencyKey(
            value(request, Field.ACQUIRER_ID), value(request, Field.STAN), transmittedAt);
    // Before the first database call: a copy that finds a row but no entry relies on it.
    return switch (inHand.enter(key)) {
      case Entered.First(RequestsInHand.Work work) -> {
        // Closed on every way out, an interrupt included, or the copies would wait in vain.
        try (work) {
          Optional<Settled> settled = settle(connectionId, request, key);
          work.settle(settled);
          yield answer(connectionId, request, settled);
        }
      }
      case Entered.Copy(RequestsInHand.Waiting first) -> {
        logDuplicate(connectionId, request);
        yield answer(connectionId, request, first.await());
      }
    };
  }

  /**
   * The answer to a request from what the journal says about its key. The request may be the first,
   * a copy, or another purchase with a used key.
   */
  private static Optional<IsoMessage> answer(
      long connectionId, IsoMessage request, Optional<Settled> settled) {
    if (settled.isEmpty()) {
      return Optional.empty();
    }
    Settled known = settled.get();
    if (!known.original().test(Content.of(request))) {
      LOG.log(WARNING, MessageChecks.line("key_reused", connectionId, request));
      return Optional.of(MessageChecks.reply(request, ResponseCode.DUPLICATE));
    }
    return Optional.of(MessageChecks.reply(request, known.code(), known.authCode()));
  }

  /** Brings the key to an end, whoever used it first. Empty if nobody may be told anything. */
  private Optional<Settled> settle(long connectionId, IsoMessage request, IdempotencyKey key)
      throws InterruptedException {
    return switch (attempt(connectionId, request, key)) {
      case Attempt.Decided(ResponseCode code, Optional<String> authCode) ->
          Optional.of(new Settled(Content.of(request)::equals, code, authCode));
      case Attempt.SendNothing _ -> Optional.empty();
      case Attempt.StoredBefore _ -> {
        logDuplicate(connectionId, request);
        yield settledBefore(connectionId, request, key);
      }
    };
  }

  /**
   * Handles the request as a new one, up to the insert that shows whether it is.
   *
   * <p>The issuer, its link and the place are looked at before the insert, so that the row starts
   * in the right state.
   */
  private Attempt attempt(long connectionId, IsoMessage request, IdempotencyKey key)
      throws InterruptedException {
    Pan card = request.pan().orElseThrow();
    Authorization stored = toStore(request, key, vault);
    if (!Luhn.isValid(card.digits())) {
      LOG.log(WARNING, MessageChecks.line("invalid_card_number", connectionId, request));
      return refuse(stored, Optional.empty(), ResponseCode.INVALID_CARD_NUMBER);
    }
    Optional<String> issuer = routes.issuerFor(card);
    if (issuer.isEmpty()) {
      LOG.log(WARNING, MessageChecks.line("no_route", connectionId, request));
      return refuse(stored, issuer, ResponseCode.ISSUER_UNAVAILABLE);
    }
    Optional<Place> free = links.tryAcquire(issuer.get());
    if (free.isEmpty()) {
      LOG.log(
          WARNING,
          MessageChecks.line("issuer_unavailable", connectionId, request)
              + " issuer="
              + issuer.get());
      return refuse(stored, issuer, ResponseCode.ISSUER_UNAVAILABLE);
    }
    // Given back on every way out, an interrupt included.
    try (Place place = free.get()) {
      return forward(connectionId, request, stored, issuer.get(), place);
    }
  }

  /** The switch answers by itself. The issuer never gets the request. */
  private Attempt refuse(Authorization stored, Optional<String> issuer, ResponseCode code) {
    return switch (journal.insertRefused(stored, issuer, code)) {
      case InsertResult.Inserted _ -> new Attempt.Decided(code, Optional.empty());
      case InsertResult.Duplicate _ -> new Attempt.StoredBefore();
      case InsertResult.Failed _ -> new Attempt.SendNothing();
    };
  }

  private Attempt forward(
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
      case InsertResult.Duplicate _ -> new Attempt.StoredBefore();
      case InsertResult.Failed _ -> new Attempt.SendNothing();
    };
  }

  /** The row says FORWARDED by now, which stays true if anything here ends in an exception. */
  private Attempt exchange(long connectionId, IsoMessage request, Forwarded forwarded, Place place)
      throws InterruptedException {
    IssuerReply reply;
    try {
      reply = place.exchange(forwarded.message(), answerTimeout);
    } catch (InterruptedException e) {
      LOG.log(WARNING, withId("authorization_interrupted", connectionId, request, forwarded.id()));
      throw e;
    }
    return switch (reply) {
      case IssuerReply.Answered(IsoMessage answer) ->
          answered(connectionId, request, forwarded.id(), answer);
      case IssuerReply.NotSent _ -> notSent(forwarded.id(), ResponseCode.ISSUER_UNAVAILABLE);
      case IssuerReply.StanInUse _ -> notSent(forwarded.id(), ResponseCode.SYSTEM_ERROR);
      case IssuerReply.NoAnswer(IssuerReply.Reason reason) ->
          switch (reason) {
            case TIMEOUT -> {
              LOG.log(WARNING, withId("issuer_timeout", connectionId, request, forwarded.id()));
              yield timedOut(forwarded.id(), ReversalReason.TIMEOUT);
            }
            case LINK_LOST -> {
              LOG.log(WARNING, withId("issuer_link_lost", connectionId, request, forwarded.id()));
              yield timedOut(forwarded.id(), ReversalReason.LINK_LOST);
            }
          };
    };
  }

  private Attempt answered(long connectionId, IsoMessage request, long id, IsoMessage answer) {
    ResponseCode code = answer.responseCode().orElseThrow();
    if (!saysWhatBecameOfTheRequest(code)) {
      LOG.log(WARNING, withId("unusable_answer", connectionId, request, id) + " rc=" + code.code());
      return timedOut(id, ReversalReason.UNUSABLE_ANSWER);
    }
    JournalState state =
        code == ResponseCode.APPROVED ? JournalState.APPROVED : JournalState.DECLINED;
    return change(id, state, code, answer.get(Field.AUTHORIZATION_CODE));
  }

  /**
   * With {@code 68} the issuer itself does not know. With {@code 94} it has seen the request
   * before, although the switch sends each one once. Either way it may hold the money.
   */
  private static boolean saysWhatBecameOfTheRequest(ResponseCode code) {
    return code != ResponseCode.RESPONSE_RECEIVED_LATE && code != ResponseCode.DUPLICATE;
  }

  /** The {@code 68} promises a reversal, so it is said only with the advice in the database. */
  private Attempt timedOut(long id, ReversalReason reason) {
    return decidedIfCommitted(
        journal.timeOut(id, reason), ResponseCode.RESPONSE_RECEIVED_LATE, Optional.empty());
  }

  /** Certain: the request never left the switch, so there is nothing to reverse. */
  private Attempt notSent(long id, ResponseCode code) {
    return change(id, JournalState.REFUSED, code, Optional.empty());
  }

  private Attempt change(long id, JournalState to, ResponseCode code, Optional<String> authCode) {
    return decidedIfCommitted(
        journal.change(id, JournalState.FORWARDED, to, code, authCode), code, authCode);
  }

  private static Attempt decidedIfCommitted(
      ChangeResult result, ResponseCode code, Optional<String> authCode) {
    return switch (result) {
      case ChangeResult.Changed _ -> new Attempt.Decided(code, authCode);
      case ChangeResult.LostRace _, ChangeResult.Failed _ -> new Attempt.SendNothing();
    };
  }

  /**
   * What the row says that has had this key for longer. If the row is still {@code FORWARDED}, it
   * was left over, because its handler would have an entry in {@link RequestsInHand}: only an
   * {@code 0400} takes that out early, after which the row is not {@code FORWARDED}. It is then
   * timed out here, whatever the content of this request: the row needs its reversal either way,
   * and copies of either content may be waiting for this result.
   */
  private Optional<Settled> settledBefore(
      long connectionId, IsoMessage request, IdempotencyKey key) {
    Optional<StoredAuthorization> found = find(connectionId, request, key);
    if (found.isEmpty()) {
      return Optional.empty();
    }
    StoredAuthorization row = found.get();
    if (row.state() != JournalState.FORWARDED) {
      return Optional.of(settled(row));
    }
    return switch (journal.timeOut(row.id(), ReversalReason.RECOVERED)) {
      case ChangeResult.Changed _ -> {
        LOG.log(WARNING, withId("recovered", connectionId, request, row.id()));
        yield Optional.of(settled(row, ResponseCode.RESPONSE_RECEIVED_LATE, Optional.empty()));
      }
      // Somebody else has ended it, and no row becomes FORWARDED again.
      case ChangeResult.LostRace _ -> find(connectionId, request, key).map(this::settled);
      case ChangeResult.Failed _ -> Optional.empty();
    };
  }

  /** The row, if it can be read and compared with. */
  private Optional<StoredAuthorization> find(
      long connectionId, IsoMessage request, IdempotencyKey key) {
    return switch (journal.find(key)) {
      case FindResult.Found(StoredAuthorization row) -> {
        if (!vault.canCompare(row.pan())) {
          LOG.log(WARNING, withId("card_key_changed", connectionId, request, row.id()));
          yield Optional.empty();
        }
        yield Optional.of(row);
      }
      // No row is ever deleted, and the insert has just met this one.
      case FindResult.NotFound _ -> throw new IllegalStateException("a stored request has no row");
      case FindResult.Failed _ -> Optional.empty();
    };
  }

  private Settled settled(StoredAuthorization row) {
    return switch (row.state()) {
      case REFUSED, DECLINED, APPROVED, TIMED_OUT ->
          settled(row, row.code().orElseThrow(), row.authCode());
      // Never 00 for something that has been reversed.
      case REVERSING, REVERSED ->
          settled(row, ResponseCode.RESPONSE_RECEIVED_LATE, Optional.empty());
      case FORWARDED -> throw new IllegalStateException("not at an end: id=" + row.id());
    };
  }

  private Settled settled(StoredAuthorization row, ResponseCode code, Optional<String> authCode) {
    return new Settled(content -> isContentOf(row, content), code, authCode);
  }

  private boolean isContentOf(StoredAuthorization row, Content content) {
    return content.amount() == row.amount()
        && content.currency().equals(row.currency())
        && content.processingCode().equals(row.processingCode())
        && vault.matches(content.card(), row.pan());
  }

  /** The key is known. Whether the content is too shows later. */
  private static void logDuplicate(long connectionId, IsoMessage request) {
    LOG.log(WARNING, MessageChecks.line("duplicate_request", connectionId, request));
  }

  private static String withId(String event, long connectionId, IsoMessage request, long id) {
    return MessageChecks.line(event, connectionId, request) + " id=" + id;
  }

  /**
   * What the journal keeps of an {@code 0100}. An {@code 0400} has the same fields of it.
   *
   * @param key that of the {@code 0100}. The card is bound to it
   */
  static Authorization toStore(IsoMessage request, IdempotencyKey key, PanVault vault) {
    return new Authorization(
        key,
        vault.protect(request.pan().orElseThrow(), key.panContext()),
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
