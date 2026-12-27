package cardswitch.server;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.INFO;
import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.server.InFlight.Place;
import cardswitch.server.card.PanVault;
import cardswitch.server.card.UnreadablePanException;
import cardswitch.server.journal.Advice;
import cardswitch.server.journal.Authorization;
import cardswitch.server.journal.ChangeResult;
import cardswitch.server.journal.ClaimResult;
import cardswitch.server.journal.RefusalResult;
import cardswitch.server.journal.SafStore;
import cardswitch.server.journal.TransmissionTime;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * Sends the reversal advices of one issuer, one at a time, and repeats each until the issuer
 * confirms it or has refused it too often (docs/design.md sections 31 and 36). Runs until it is
 * interrupted. It keeps nothing in memory from one advice to the next: what is still to do is in
 * the database.
 */
final class SafWorker implements Runnable {

  private static final System.Logger LOG = System.getLogger(SafWorker.class.getName());

  /** Field 90 names the forwarding institution too, and there is none. */
  private static final String NO_FORWARDER = "0".repeat(11);

  private final String issuerId;
  private final Supplier<Optional<Place>> places;
  private final SafStore saf;
  private final PanVault vault;
  private final Duration answerTimeout;
  private final Duration idlePause;
  // Since the start. For the metrics.
  private final LongAdder refusals = new LongAdder();

  /**
   * @param places takes the issuer's place for an advice, without waiting; empty if the link is
   *     down
   */
  SafWorker(
      String issuerId,
      Supplier<Optional<Place>> places,
      SafStore saf,
      PanVault vault,
      IssuerLinkConfig config) {
    this.issuerId = issuerId;
    this.places = places;
    this.saf = saf;
    this.vault = vault;
    this.answerTimeout = config.answerTimeout();
    this.idlePause = config.adviceIdlePause();
  }

  String issuerId() {
    return issuerId;
  }

  /** Answers of the issuer that refused an advice, since the start. */
  long refusals() {
    return refusals.sum();
  }

  String threadName() {
    return "issuer-" + issuerId + "-saf";
  }

  @Override
  public void run() {
    try {
      while (true) {
        if (!sendNext()) {
          Thread.sleep(idlePause);
        }
      }
    } catch (InterruptedException e) {
      // Shutdown. An advice in hand is still PENDING, and due again after its pause.
      Thread.currentThread().interrupt();
    }
  }

  /**
   * One attempt of one advice.
   *
   * @return false if nothing was sent, so that the worker has to pause
   */
  private boolean sendNext() throws InterruptedException {
    try {
      // The place first: while the link is down no attempt is counted.
      Optional<Place> free = places.get();
      if (free.isEmpty()) {
        return false;
      }
      try (Place place = free.get()) {
        return claimAndSend(place);
      }
    } catch (RuntimeException | Error e) {
      // One advice must not stop the others. It is due again after its pause. Any Error too: nobody
      // starts this thread again, and the issuer would get no reversal until a restart.
      logFault(e);
      return false;
    }
  }

  private void logFault(Throwable fault) {
    try {
      LOG.log(ERROR, "event=bug issuer=" + issuerId + " error=" + fault.getClass().getName());
    } catch (RuntimeException | Error _) {
      // Out of memory, most likely. The worker matters more than the line.
    }
  }

  private boolean claimAndSend(Place place) throws InterruptedException {
    return switch (saf.claim(issuerId)) {
      case ClaimResult.Claimed(Advice advice) -> attempt(advice, place);
      case ClaimResult.NothingDue _, ClaimResult.Failed _ -> false;
    };
  }

  /**
   * @return false if the link did not take the advice. It is about to be down, so without a pause
   *     the next advices would use up an attempt each for nothing
   */
  private boolean attempt(Advice advice, Place place) throws InterruptedException {
    IsoMessage message;
    try {
      message = message(advice);
    } catch (UnreadablePanException e) {
      LOG.log(ERROR, line("advice_unreadable", advice));
      return true;
    }
    IssuerReply reply = place.exchange(message, answerTimeout);
    switch (reply) {
      case IssuerReply.Answered(IsoMessage answer) ->
          answered(advice, answer.responseCode().orElseThrow());
      case IssuerReply.NotSent _ -> unanswered(advice, "not_sent");
      case IssuerReply.StanInUse _ -> unanswered(advice, "stan_in_use");
      case IssuerReply.NoAnswer(IssuerReply.Reason reason) ->
          unanswered(
              advice,
              switch (reason) {
                case TIMEOUT -> "timeout";
                case LINK_LOST -> "link_lost";
              });
    }
    return !(reply instanceof IssuerReply.NotSent);
  }

  /** A {@code 94} says that the issuer has the advice already, which is all that is wanted. */
  private void answered(Advice advice, ResponseCode code) {
    if (code != ResponseCode.APPROVED && code != ResponseCode.DUPLICATE) {
      refusals.increment();
      LOG.log(WARNING, line("advice_refused", advice) + " rc=" + code.code());
      if (saf.refuse(advice, code) instanceof RefusalResult.DeadLetter(int refusals)) {
        LOG.log(
            ERROR, line("dead_letter", advice) + " refusals=" + refusals + " rc=" + code.code());
      }
      return;
    }
    // If the commit fails the advice stays PENDING, and the issuer gets a repeat.
    if (saf.finish(advice, code) instanceof ChangeResult.Changed) {
      LOG.log(INFO, line("advice_confirmed", advice) + " rc=" + code.code());
    }
  }

  private void unanswered(Advice advice, String reason) {
    LOG.log(WARNING, line("advice_unanswered", advice) + " reason=" + reason);
  }

  private String line(String event, Advice advice) {
    return "event="
        + event
        + " issuer="
        + issuerId
        + " saf="
        + advice.id()
        + " id="
        + advice.journalId()
        + " stan="
        + advice.stan()
        + " attempt="
        + (advice.earlierAttempts() + 1);
  }

  /** Only the type differs from one attempt to the next, so any answer fits any attempt. */
  private IsoMessage message(Advice advice) {
    Authorization original = advice.original();
    Pan card = vault.reveal(original.pan(), original.key().panContext());
    IsoMessage.Builder message =
        IsoMessage.builder(
                advice.earlierAttempts() == 0 ? Mti.REVERSAL_ADVICE : Mti.REVERSAL_ADVICE_REPEAT)
            .pan(card)
            .set(Field.PROCESSING_CODE, original.processingCode())
            .amount(original.amount())
            .set(Field.TRANSMISSION_DATE_TIME, TransmissionTime.format(advice.transmittedAt()))
            .set(Field.STAN, advice.stan())
            .set(Field.LOCAL_TIME, original.localTime())
            .set(Field.LOCAL_DATE, original.localDate())
            .set(Field.ACQUIRER_ID, original.key().acquirerId())
            .set(Field.RETRIEVAL_REFERENCE, original.rrn())
            .set(Field.TERMINAL_ID, original.terminalId())
            .set(Field.MERCHANT_ID, original.merchantId())
            .set(Field.CURRENCY, original.currency())
            .set(Field.ORIGINAL_DATA_ELEMENTS, originalData(advice));
    advice.authCode().ifPresent(code -> message.set(Field.AUTHORIZATION_CODE, code));
    return message.build();
  }

  /** Names the switch's own {@code 0100}, which is the one the issuer knows. */
  private static String originalData(Advice advice) {
    return Mti.AUTHORIZATION_REQUEST.code()
        + advice.originalStan()
        + TransmissionTime.format(advice.originalTransmittedAt())
        + advice.original().key().acquirerId()
        + NO_FORWARDER;
  }
}
