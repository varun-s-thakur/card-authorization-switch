package cardswitch.issuer;

import static java.lang.System.Logger.Level.WARNING;

import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The issuer's answer to an authorization, what a reversal does to it, and the balances of the
 * cards (docs/design.md section 29). Safe to use from many threads.
 */
public final class IssuerRules {

  /** What an advice did. */
  public enum Reversal {
    /** The amount is back on the card. */
    MONEY_RETURNED,
    /** It was declined, or undone before. */
    NOTHING_TO_UNDO,
    /** The request is not known. If it still comes, it is declined. */
    REQUEST_NOT_SEEN
  }

  /**
   * One request, or the advice for one that has not come yet.
   *
   * @param seen whether the request itself has come
   * @param reversed whether an advice for it has come
   * @param taken what is taken from a card for it and not given back
   */
  private record Remembered(boolean seen, boolean reversed, Optional<Taken> taken) {}

  private record Taken(Pan card, long amount) {}

  private static final System.Logger LOG = System.getLogger(IssuerRules.class.getName());

  // One lock for all that changes. A request and its advice can come at the same time over two
  // connections: finding the one and changing the balance for the other must be one step.
  private final Object lock = new Object();

  // What each card has left. Guarded by the lock.
  private final Map<Pan, Long> balances = new HashMap<>();

  // The oldest is forgotten when there are more than the limit. Guarded by the lock.
  private final Map<RequestKey, Remembered> requests;

  // Guarded by the lock.
  private long requestsSeenBefore;

  // Guarded by the lock.
  private long advicesSeenBefore;

  private final long limit;
  private final int declinePercent;
  private final long seed;

  /**
   * @param balance what each card holds at the start, in minor units
   * @param limit the largest amount of one purchase, in minor units
   * @param declinePercent how many of 100 otherwise good requests get {@code 05}
   * @param keptRequests how many requests and reversals are remembered
   */
  public IssuerRules(
      List<Pan> cards, long balance, long limit, int declinePercent, long seed, int keptRequests) {
    cards.forEach(card -> balances.put(card, balance));
    this.limit = limit;
    this.declinePercent = declinePercent;
    this.seed = seed;
    this.requests = new BoundedMap<>(keptRequests);
  }

  /**
   * Decides, and takes the amount from the balance if the answer is an approval. The first rule
   * that matches wins: already reversed {@code 05}, unknown card {@code 14}, over the limit {@code
   * 61}, over the balance {@code 51}, picked by chance {@code 05}.
   *
   * <p>A request that was seen before is counted, but decided like any other. So a switch that
   * sends one twice can be found by the balance.
   *
   * @param rrn field 37, from which the random choices are made
   */
  public Decision decide(RequestKey key, Pan card, long amount, String rrn) {
    boolean seenBefore;
    Decision decision;
    synchronized (lock) {
      Remembered before = requests.get(key);
      seenBefore = before != null && before.seen();
      if (seenBefore) {
        requestsSeenBefore++;
      }
      boolean reversed = before != null && before.reversed();
      decision =
          reversed ? new Decision.Declined(ResponseCode.DO_NOT_HONOUR) : decide(card, amount, rrn);
      if (decision instanceof Decision.Approved) {
        requests.put(key, new Remembered(true, false, Optional.of(new Taken(card, amount))));
      } else if (!seenBefore) {
        // One that was seen keeps its entry: if it was approved, that still has to be undone.
        requests.put(key, new Remembered(true, reversed, Optional.empty()));
      }
    }
    if (seenBefore) {
      LOG.log(WARNING, "event=request_seen_before stan=" + key.stan());
    }
    return decision;
  }

  private Decision decide(Pan card, long amount, String rrn) {
    Long balance = balances.get(card);
    if (balance == null) {
      return new Decision.Declined(ResponseCode.INVALID_CARD_NUMBER);
    }
    if (amount > limit) {
      return new Decision.Declined(ResponseCode.EXCEEDS_LIMIT);
    }
    if (amount > balance) {
      return new Decision.Declined(ResponseCode.INSUFFICIENT_FUNDS);
    }
    if (Chance.picks(seed, rrn, Chance.Choice.DECLINE, declinePercent)) {
      return new Decision.Declined(ResponseCode.DO_NOT_HONOUR);
    }
    balances.put(card, balance - amount);
    int code = Chance.of(seed, rrn, Chance.Choice.AUTHORIZATION_CODE).nextInt(1_000_000);
    return new Decision.Approved(String.valueOf(1_000_000 + code).substring(1));
  }

  /**
   * Undoes a request, once: the amount of an approval goes back to its card however often the
   * advice comes. An advice for a request that is not known is remembered.
   */
  public Reversal reverse(RequestKey original) {
    synchronized (lock) {
      Remembered request = requests.get(original);
      boolean seen = request != null && request.seen();
      if (request != null && request.reversed()) {
        advicesSeenBefore++;
      }
      Optional<Taken> taken = request == null ? Optional.empty() : request.taken();
      requests.put(original, new Remembered(seen, true, Optional.empty()));
      taken.ifPresent(back -> balances.merge(back.card(), back.amount(), Long::sum));
      if (taken.isPresent()) {
        return Reversal.MONEY_RETURNED;
      }
      return seen ? Reversal.NOTHING_TO_UNDO : Reversal.REQUEST_NOT_SEEN;
    }
  }

  /** What a card has left; empty for a card this issuer does not have. */
  public OptionalLong balance(Pan card) {
    synchronized (lock) {
      Long balance = balances.get(card);
      return balance == null ? OptionalLong.empty() : OptionalLong.of(balance);
    }
  }

  /** How many requests came whose key had come before. A correct switch causes none. */
  public long requestsSeenBefore() {
    synchronized (lock) {
      return requestsSeenBefore;
    }
  }

  /** How many advices came for a request that an advice had reversed before. */
  public long advicesSeenBefore() {
    synchronized (lock) {
      return advicesSeenBefore;
    }
  }

  /** Forgets the entry that was put in first when there are too many. */
  @SuppressWarnings("serial") // Never serialized.
  private static final class BoundedMap<K, V> extends LinkedHashMap<K, V> {
    private final int most;

    BoundedMap(int most) {
      this.most = most;
    }

    @Override
    protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
      return size() > most;
    }
  }
}
