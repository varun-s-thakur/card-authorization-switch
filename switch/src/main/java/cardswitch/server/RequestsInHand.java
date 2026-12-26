package cardswitch.server;

import static java.lang.System.Logger.Level.WARNING;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Pan;
import cardswitch.iso.ResponseCode;
import cardswitch.server.journal.IdempotencyKey;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/**
 * The authorizations that are being worked on, so that a copy can wait for the result of the first
 * (docs/design.md section 33). It is not what keeps a request from being forwarded twice: that is
 * the unique key of the journal.
 *
 * <p>A key is entered before the first database call of its request and leaves when the work has
 * ended, or when an {@code 0400} has undone the request. So a stored key that is not in here
 * belongs to a row that nobody works on, or to one that is no longer {@code FORWARDED}.
 */
final class RequestsInHand {

  /**
   * How long a copy waits. Longer than the 22 s that the first can take, unless it also loses a
   * race for its row, and shorter than the 30 s after which a connection without a free permit
   * closes (docs/design.md section 19).
   */
  static final Duration COPY_WAIT = Duration.ofSeconds(25);

  /** What a copy has in common with the first. With other content it is another purchase. */
  record Content(Pan card, long amount, String currency, String processingCode) {

    static Content of(IsoMessage request) {
      return new Content(
          request.pan().orElseThrow(),
          request.amount().orElseThrow(),
          request.get(Field.CURRENCY).orElseThrow(),
          request.get(Field.PROCESSING_CODE).orElseThrow());
    }
  }

  /**
   * What the journal says about a key, committed.
   *
   * @param original accepts the content of the row. That need not be the content of the request
   *     that was entered here: it may itself have come with a used key
   * @param code what every request with that content is answered
   * @param authCode field 38, for an approval
   */
  record Settled(Predicate<Content> original, ResponseCode code, Optional<String> authCode) {}

  /** What a request is when it is entered. */
  sealed interface Entered {

    /** Nobody works on its key. The caller does now, and must close this in the end. */
    record First(Work work) implements Entered {}

    /** Somebody works on its key already. */
    record Copy(Waiting waiting) implements Entered {}
  }

  private static final System.Logger LOG = System.getLogger(RequestsInHand.class.getName());

  // It needs no cap or eviction of its own: every entry belongs to a running handler, and the
  // permits of the connections limit those.
  private final ConcurrentMap<IdempotencyKey, CompletableFuture<Optional<Settled>>> inHand;
  private final Duration copyWait;

  /**
   * @param copyWait how long a copy waits for the first
   */
  RequestsInHand(Duration copyWait) {
    this(copyWait, new ConcurrentHashMap<>());
  }

  /**
   * @param empty a map that a test can stop at the steps of the race between a copy and the end of
   *     the first
   */
  RequestsInHand(
      Duration copyWait,
      ConcurrentMap<IdempotencyKey, CompletableFuture<Optional<Settled>>> empty) {
    this.copyWait = Objects.requireNonNull(copyWait, "copyWait");
    this.inHand = empty;
  }

  /** Never blocks. */
  Entered enter(IdempotencyKey key) {
    CompletableFuture<Optional<Settled>> result = new CompletableFuture<>();
    Entered first = new Entered.First(new Work(key, result));
    boolean returned = false;
    try {
      CompletableFuture<Optional<Settled>> earlier = inHand.putIfAbsent(key, result);
      Entered entered = earlier == null ? first : new Entered.Copy(new Waiting(key, earlier));
      returned = true;
      return entered;
    } finally {
      // Out of memory, maybe with the key in the map already. Nobody would ever take it out, and
      // every copy would wait in vain.
      if (!returned) {
        result.complete(Optional.empty());
        inHand.remove(key, result);
      }
    }
  }

  /**
   * An {@code 0400} has undone the request with this key, whoever works on it. Copies that wait
   * already still get the result of that work. One that comes from now on is a first of its own and
   * reads the row, so it can't get an approval that was committed before the reversal.
   *
   * <p>Only after the commit of the reversal: while the row is {@code FORWARDED}, a request that
   * finds no entry takes it for left over.
   */
  void forget(IdempotencyKey key) {
    inHand.remove(key);
  }

  int size() {
    return inHand.size();
  }

  /** The right and the duty to work on a key. */
  final class Work implements AutoCloseable {

    private final IdempotencyKey key;
    private final CompletableFuture<Optional<Settled>> result;

    private Work(IdempotencyKey key, CompletableFuture<Optional<Settled>> result) {
      this.key = key;
      this.result = result;
    }

    /**
     * Tells the copies.
     *
     * @param settled only what is committed. Empty means that nobody may be told anything
     */
    void settle(Optional<Settled> settled) {
      result.complete(settled);
    }

    /**
     * Takes the key out. Without a call of {@link #settle} the copies get nothing: they must never
     * be left with a result that nobody will give.
     */
    @Override
    public void close() {
      result.complete(Optional.empty());
      inHand.remove(key, result);
    }
  }

  /** A copy's view of the first. */
  final class Waiting {

    private final IdempotencyKey key;
    private final CompletableFuture<Optional<Settled>> result;

    private Waiting(IdempotencyKey key, CompletableFuture<Optional<Settled>> result) {
      this.key = key;
      this.result = result;
    }

    /**
     * Blocks until the first is done, for at most the wait of a copy. It holds no lock, place or
     * database connection.
     *
     * @return empty if nothing may be sent
     * @throws InterruptedException at shutdown
     */
    Optional<Settled> await() throws InterruptedException {
      try {
        return result.get(copyWait.toNanos(), NANOSECONDS);
      } catch (TimeoutException e) {
        LOG.log(WARNING, "event=copy_gave_up acquirer=" + key.acquirerId() + " stan=" + key.stan());
        return Optional.empty();
      } catch (ExecutionException e) {
        throw new IllegalStateException("a result is never completed with an exception", e);
      }
    }
  }
}
