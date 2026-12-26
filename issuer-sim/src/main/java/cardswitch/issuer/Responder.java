package cardswitch.issuer;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * From a decoded message to the answer and how long it waits (docs/design.md sections 14 and 29).
 * Shared by all connections.
 */
final class Responder {

  /** An answer, and how long after the request it is to be sent. */
  record Answer(IsoMessage message, Duration delay) {}

  private static final System.Logger LOG = System.getLogger(Responder.class.getName());

  private static final String ECHO_TEST = "301";

  private final IssuerSimConfig config;
  private final IssuerRules rules;
  // Holds the last config.keptDecisions() of them, the oldest dropped first. Guarded by itself.
  private final Deque<IssuerSim.Answered> decisions = new ArrayDeque<>();
  private final AtomicLong answersDropped = new AtomicLong();

  Responder(IssuerSimConfig config, IssuerRules rules) {
    this.config = config;
    this.rules = rules;
  }

  /** The answer, or empty if the message is to be dropped or its answer is to be lost. */
  Optional<Answer> answer(long connection, DecodeResult decoded) {
    return switch (decoded) {
      case DecodeResult.Unreadable unreadable -> {
        LOG.log(
            WARNING,
            "event=unreadable_message conn="
                + connection
                + " fault="
                + unreadable.fault()
                + " field="
                + unreadable.field()
                + " offset="
                + unreadable.offset()
                + " length="
                + unreadable.length());
        yield Optional.empty();
      }
      case DecodeResult.Invalid invalid -> invalid(connection, invalid);
      case DecodeResult.Valid valid -> valid(connection, valid.message());
    };
  }

  /** The RRN and code of the last decisions, the oldest first. */
  List<IssuerSim.Answered> decisions() {
    synchronized (decisions) {
      return List.copyOf(decisions);
    }
  }

  /** How many answers the drop percentage has lost. */
  long answersDropped() {
    return answersDropped.get();
  }

  private Optional<Answer> invalid(long connection, DecodeResult.Invalid invalid) {
    Optional<Mti> response = invalid.mti().response();
    if (response.isEmpty()) {
      LOG.log(
          WARNING, "event=invalid_response conn=" + connection + " mti=" + invalid.mti().code());
      return Optional.empty();
    }
    // The type is looked at before the violations, as in the order of checks of section 14.
    ResponseCode code =
        accepted(invalid.mti()) ? ResponseCode.FORMAT_ERROR : ResponseCode.INVALID_TRANSACTION;
    return refuse(connection, response.orElseThrow(), invalid.validFields(), code);
  }

  private Optional<Answer> valid(long connection, IsoMessage request) {
    Optional<Mti> response = request.mti().response();
    if (response.isEmpty()) {
      // This issuer asks nothing, so no response can be one it waits for.
      LOG.log(
          WARNING, "event=unmatched_response conn=" + connection + " mti=" + request.mti().code());
      return Optional.empty();
    }
    Mti type = response.orElseThrow();
    if (request.mti() == Mti.AUTHORIZATION_REQUEST) {
      return unlessLost(
          connection,
          request,
          Chance.Choice.LOSE_AUTHORIZATION,
          authorize(connection, type, request));
    }
    if (request.mti() == Mti.REVERSAL_ADVICE) {
      return unlessLost(
          connection, request, Chance.Choice.LOSE_ADVICE, reverse(connection, type, request));
    }
    if (request.mti() == Mti.REVERSAL_ADVICE_REPEAT) {
      // Never lost: the choice would be the same each time, and the advice would have no end.
      return Optional.of(reverse(connection, type, request));
    }
    if (request.mti() == Mti.NETWORK_REQUEST
        && request.get(Field.NETWORK_MANAGEMENT_CODE).equals(Optional.of(ECHO_TEST))) {
      LOG.log(DEBUG, "event=echo conn=" + connection);
      IsoMessage echo = echoing(type, request).responseCode(ResponseCode.APPROVED).build();
      return Optional.of(new Answer(echo, config.latency()));
    }
    return refuse(connection, type, request, ResponseCode.INVALID_TRANSACTION);
  }

  /** Empty if this answer is one that gets lost. The request has been decided all the same. */
  private Optional<Answer> unlessLost(
      long connection, IsoMessage request, Chance.Choice choice, Answer answer) {
    String rrn = request.get(Field.RETRIEVAL_REFERENCE).orElseThrow();
    if (!Chance.picks(config.seed(), rrn, choice, config.dropPercent())) {
      return Optional.of(answer);
    }
    answersDropped.incrementAndGet();
    LOG.log(
        DEBUG,
        "event=answer_dropped conn="
            + connection
            + " mti="
            + request.mti().code()
            + " stan="
            + request.get(Field.STAN).orElseThrow());
    return Optional.empty();
  }

  private Answer authorize(long connection, Mti type, IsoMessage request) {
    Pan card = request.pan().orElseThrow();
    String rrn = request.get(Field.RETRIEVAL_REFERENCE).orElseThrow();
    Decision decision =
        rules.decide(RequestKey.of(request), card, request.amount().orElseThrow(), rrn);
    remember(new IssuerSim.Answered(rrn, decision.code()));
    IsoMessage.Builder answer = echoing(type, request).responseCode(decision.code());
    if (decision instanceof Decision.Approved approved) {
      answer.set(Field.AUTHORIZATION_CODE, approved.authorizationCode());
    }
    boolean slow = Chance.picks(config.seed(), rrn, Chance.Choice.SLOW, config.slowPercent());
    LOG.log(
        DEBUG,
        "event=authorization conn="
            + connection
            + " stan="
            + request.get(Field.STAN).orElseThrow()
            + " card="
            + card.masked()
            + " rc="
            + decision.code().code()
            + " slow="
            + slow);
    return new Answer(answer.build(), slow ? config.slowDelay() : config.latency());
  }

  /** An advice is always accepted: the issuer is told, not asked. */
  private Answer reverse(long connection, Mti type, IsoMessage advice) {
    IssuerRules.Reversal reversal = rules.reverse(RequestKey.ofOriginal(advice));
    LOG.log(
        DEBUG,
        "event=reversal conn="
            + connection
            + " mti="
            + advice.mti().code()
            + " stan="
            + advice.get(Field.STAN).orElseThrow()
            + " card="
            + advice.pan().orElseThrow().masked()
            + " result="
            + reversal.name().toLowerCase(Locale.ROOT));
    IsoMessage answer = echoing(type, advice).responseCode(ResponseCode.APPROVED).build();
    return new Answer(answer, config.latency());
  }

  private Optional<Answer> refuse(
      long connection, Mti type, IsoMessage request, ResponseCode code) {
    LOG.log(
        WARNING,
        "event=request_refused conn="
            + connection
            + " mti="
            + request.mti().code()
            + " rc="
            + code.code());
    IsoMessage answer = echoing(type, request).responseCode(code).build();
    return Optional.of(new Answer(answer, config.latency()));
  }

  /** A response with the fields it copies from the request, as far as the request has them. */
  private static IsoMessage.Builder echoing(Mti type, IsoMessage request) {
    IsoMessage.Builder response = IsoMessage.builder(type);
    for (Field field : type.echoedFields()) {
      request.get(field).ifPresent(value -> response.set(field, value));
    }
    return response;
  }

  private static boolean accepted(Mti mti) {
    return mti == Mti.NETWORK_REQUEST || mti == Mti.AUTHORIZATION_REQUEST || isAdvice(mti);
  }

  private static boolean isAdvice(Mti mti) {
    return mti == Mti.REVERSAL_ADVICE || mti == Mti.REVERSAL_ADVICE_REPEAT;
  }

  private void remember(IssuerSim.Answered answered) {
    synchronized (decisions) {
      if (decisions.size() == config.keptDecisions()) {
        decisions.removeFirst();
      }
      decisions.addLast(answered);
    }
  }
}
