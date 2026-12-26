package cardswitch.server;

import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.ResponseCode;
import cardswitch.server.card.PanVault;
import cardswitch.server.journal.FindResult;
import cardswitch.server.journal.FindReversalResult;
import cardswitch.server.journal.IdempotencyKey;
import cardswitch.server.journal.Journal;
import cardswitch.server.journal.Reversal;
import cardswitch.server.journal.ReversalResult;
import cardswitch.server.journal.StoredAuthorization;
import java.time.Duration;
import java.util.Optional;

/**
 * Takes over an acquirer's {@code 0400} (docs/design.md section 32). It undoes the {@code 0100}
 * whatever state that is in, also if it has not come yet. The issuer hears of it from the {@link
 * SafWorker}, so the {@code 00} needs no issuer: it says that the reversal is stored.
 *
 * <p>Nothing is locked between the look at the row and the change. If the row has moved on in
 * between, the change does nothing and the handler looks again. States only move forward, so this
 * ends.
 *
 * <p>One serves all connections.
 */
final class ReversalHandler implements AcquirerHandler.Reverser {

  /**
   * No new round starts after this. The last one has at most four database calls of 6 s each, so
   * all of it stays below the 30 s that a reader waits for a permit (section 19).
   */
  static final Duration TIME_FOR_ROUNDS = Duration.ofSeconds(5);

  /**
   * Enough for every race at once: the original appears, is approved and is reversed by another
   * {@code 0400}, and then the key of this one appears.
   */
  static final int MOST_ROUNDS = 5;

  /** What one look at the reversal and its original has led to. */
  private sealed interface Round {

    /** The acquirer may be told: it is committed, or nothing had to be stored. */
    record Decided(ResponseCode code) implements Round {}

    /** A commit failed, or the row can't be compared with. Nobody may be told anything. */
    record SendNothing() implements Round {}

    /** Something has changed since the look. */
    record LookAgain() implements Round {}
  }

  private static final System.Logger LOG = System.getLogger(ReversalHandler.class.getName());

  private final Journal journal;
  private final PanVault vault;
  private final RequestsInHand inHand;
  private final Duration timeForRounds;

  /**
   * @param inHand that of the {@link AuthorizationHandler}
   * @param timeForRounds how long after the start a new round may begin
   */
  ReversalHandler(Journal journal, PanVault vault, RequestsInHand inHand, Duration timeForRounds) {
    this.journal = journal;
    this.vault = vault;
    this.inHand = inHand;
    this.timeForRounds = timeForRounds;
  }

  @Override
  public Optional<IsoMessage> reverse(long connectionId, IsoMessage request, Reversal reversal) {
    long start = System.nanoTime();
    int rounds = 0;
    do {
      switch (round(connectionId, request, reversal)) {
        case Round.Decided(ResponseCode code) -> {
          if (code == ResponseCode.APPROVED) {
            // After the commit and before the answer: an 0100 that is sent after the 0410 has to
            // read the row, not to wait for the result of a request that was approved before.
            inHand.forget(reversal.original());
          }
          return Optional.of(MessageChecks.reply(request, code));
        }
        case Round.SendNothing _ -> {
          return Optional.empty();
        }
        case Round.LookAgain _ -> rounds++;
      }
    } while (rounds < MOST_ROUNDS && System.nanoTime() - start < timeForRounds.toNanos());
    LOG.log(
        WARNING,
        MessageChecks.line("reversal_given_up", connectionId, request) + " rounds=" + rounds);
    return Optional.empty();
  }

  private Round round(long connectionId, IsoMessage request, Reversal reversal) {
    return switch (journal.findReversal(reversal.key())) {
      case FindReversalResult.Found(IdempotencyKey original) -> {
        LOG.log(WARNING, MessageChecks.line("duplicate_request", connectionId, request));
        if (original.equals(reversal.original())) {
          yield new Round.Decided(ResponseCode.APPROVED);
        }
        LOG.log(WARNING, MessageChecks.line("key_reused", connectionId, request));
        yield new Round.Decided(ResponseCode.DUPLICATE);
      }
      case FindReversalResult.NotFound _ -> undo(connectionId, request, reversal);
      case FindReversalResult.Failed _ -> new Round.SendNothing();
    };
  }

  private Round undo(long connectionId, IsoMessage request, Reversal reversal) {
    return switch (journal.find(reversal.original())) {
      case FindResult.Found(StoredAuthorization row) -> {
        if (!vault.canCompare(row.pan())) {
          LOG.log(WARNING, withId("card_key_changed", connectionId, request, row));
          yield new Round.SendNothing();
        }
        if (!fits(request, row)) {
          LOG.log(WARNING, withId("reversal_mismatch", connectionId, request, row));
          yield new Round.Decided(ResponseCode.INVALID_TRANSACTION);
        }
        yield afterStoring(change(row, reversal));
      }
      case FindResult.NotFound _ -> {
        ReversalResult result =
            journal.insertReversed(
                AuthorizationHandler.toStore(request, reversal.original(), vault), reversal);
        if (result instanceof ReversalResult.Stored) {
          LOG.log(WARNING, MessageChecks.line("reversed_before_request", connectionId, request));
        }
        yield afterStoring(result);
      }
      case FindResult.Failed _ -> new Round.SendNothing();
    };
  }

  /** The table of section 32. The state decides, never the columns. */
  private ReversalResult change(StoredAuthorization row, Reversal reversal) {
    return switch (row.state()) {
      case APPROVED -> journal.reverseApproved(row.id(), reversal);
      case FORWARDED -> journal.reverseForwarded(row.id(), reversal);
      // There is an advice already, or nothing is held.
      case TIMED_OUT, REVERSING, REVERSED, DECLINED, REFUSED ->
          journal.addReversal(row.id(), reversal);
    };
  }

  private static Round afterStoring(ReversalResult result) {
    return switch (result) {
      case ReversalResult.Stored _ -> new Round.Decided(ResponseCode.APPROVED);
      case ReversalResult.LostRace _, ReversalResult.KeyTaken _ -> new Round.LookAgain();
      case ReversalResult.Failed _ -> new Round.SendNothing();
    };
  }

  /** There are no partial reversals, so the amount has to be that of the original. */
  private boolean fits(IsoMessage request, StoredAuthorization row) {
    return request.amount().orElseThrow() == row.amount()
        && request.get(Field.CURRENCY).orElseThrow().equals(row.currency())
        && vault.matches(request.pan().orElseThrow(), row.pan());
  }

  private static String withId(
      String event, long connectionId, IsoMessage request, StoredAuthorization row) {
    return MessageChecks.line(event, connectionId, request) + " id=" + row.id();
  }
}
