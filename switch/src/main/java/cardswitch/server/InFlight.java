package cardswitch.server;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Mti;
import cardswitch.server.Connection.SendResult;
import cardswitch.server.IssuerReply.NoAnswer;
import cardswitch.server.IssuerReply.Reason;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongConsumer;

/**
 * The requests that wait for one issuer (docs/design.md section 25). The places belong to the
 * issuer and outlive a connection: one taken before a reconnect counts until its holder is done.
 * The map of waiting requests belongs to one connection, so that an answer can't meet a request
 * sent on another.
 */
final class InFlight {

  /** Puts a request on its way, as {@link Connection#send} does. */
  @FunctionalInterface
  interface Sender {
    SendResult send(IsoMessage request);
  }

  /** What an answer from the issuer belongs to. */
  sealed interface Match {

    /** To a waiting request, which has it now. */
    record Matched() implements Match {}

    /** To none that is waiting. */
    record Unknown() implements Match {}

    /** Its STAN is that of a waiting request but these fields are not. That one keeps waiting. */
    record Mismatched(List<Field> fields) implements Match {}
  }

  /** A response may leave out other echoed fields if it is a 30 or a 12, but never these. */
  private static final Set<Field> ALWAYS_COMPARED =
      Set.of(Field.STAN, Field.TRANSMISSION_DATE_TIME);

  /** For the reversal advices of the issuer, which are sent one at a time. */
  static final int ADVICE_PLACES = 1;

  /** Echoes of one connection that can still be answered: as many as may be missed in a row. */
  static final int ECHOES_REMEMBERED = IssuerLinkConfig.MOST_MISSED_ECHOES;

  // Taken without waiting: when none is free, the request is refused.
  private final Semaphore places;

  // Apart from the others. An issuer that answers nothing fills those with purchases, and its
  // reversals would never get in.
  private final Semaphore advicePlaces = new Semaphore(ADVICE_PLACES);

  private final int maxPlaces;
  private final Clock clock;
  private final LongConsumer answerTimes;

  // Set by the reader threads, for the metrics only: the link counts its misses with the time of
  // each connection. A reader that was held up for longer than a reconnect takes could put back an
  // older time, until the next answer. That is accepted.
  private volatile Optional<Instant> lastMatch = Optional.empty();

  // Since the start, over all connections of the issuer. For the metrics.
  private final LongAdder timeouts = new LongAdder();
  private final LongAdder adviceTimeouts = new LongAdder();

  /**
   * @param answerTimes gets the nanoseconds from the send of each purchase to its answer, on the
   *     thread that waited. It must not block
   */
  InFlight(int maxPlaces, Clock clock, LongConsumer answerTimes) {
    this.maxPlaces = maxPlaces;
    this.clock = clock;
    this.answerTimes = answerTimes;
    this.places = new Semaphore(maxPlaces);
  }

  /** Places for purchases that are taken now. */
  int taken() {
    return maxPlaces - places.availablePermits();
  }

  /** Purchases that waited their whole time for an answer. */
  long timeouts() {
    return timeouts.sum();
  }

  /** The same for reversal advices. */
  long adviceTimeouts() {
    return adviceTimeouts.sum();
  }

  /** When a response last matched, over all connections; empty before the first. */
  Optional<Instant> lastMatch() {
    return lastMatch;
  }

  Requests newConnection() {
    return newConnection(new ConcurrentHashMap<>());
  }

  /**
   * @param empty a map that a test can stop at the steps of the closing race
   */
  Requests newConnection(ConcurrentMap<String, WaitingRequest> empty) {
    return new Requests(empty);
  }

  int freePlaces() {
    return places.availablePermits();
  }

  int freeAdvicePlaces() {
    return advicePlaces.availablePermits();
  }

  /** Whether a response is of the type that answers a request. */
  private static boolean answers(IsoMessage response, IsoMessage sent) {
    return sent.mti().response().equals(Optional.of(response.mti()));
  }

  /** The echoed fields of a response that are not those of the request, in ascending order. */
  private static List<Field> differences(IsoMessage sent, IsoMessage response) {
    return response.mti().echoedFields().stream()
        .filter(field -> {
          Optional<String> echoed = response.get(field);
          return echoed.isEmpty()
              ? ALWAYS_COMPARED.contains(field)
              : !echoed.equals(sent.get(field));
        })
        .toList();
  }

  /** A request that waits: what was sent to the issuer, and where its reply goes, once. */
  static final class WaitingRequest {
    private final IsoMessage sent;
    private final CompletableFuture<IssuerReply> reply = new CompletableFuture<>();

    private WaitingRequest(IsoMessage sent) {
      this.sent = sent;
    }
  }

  /**
   * The requests that wait on one connection, and what was heard on it. It gives places from the
   * first answered echo on, until the link is lost (docs/design.md section 35).
   */
  final class Requests {

    // By STAN. It needs no cap or eviction of its own: every entry belongs to the holder of a
    // place, who waits with a deadline and then removes it.
    private final ConcurrentMap<String, WaitingRequest> waiting;

    // The closing race. A request goes into the map first and looks at this mark second; the
    // closing thread sets the mark first and empties the map second. So at least one of the two
    // sees the other, and no request waits for a link that is gone.
    private volatile boolean linkLost;

    // The last echoes sent, the oldest first; one too many pushes the oldest out. The link thread
    // adds, the reader takes out the one that was answered. Each replaces the whole list with
    // compare-and-set, so that neither undoes what the other did meanwhile.
    private final AtomicReference<List<IsoMessage>> echoes = new AtomicReference<>(List.of());

    // The reader sets these three, in this order: the time of the last match, at every match; the
    // mark of the first answered echo; the latch. Whoever takes a place reads the mark, so the
    // issuer is up without the link thread. The link thread waits for the latch and reads the mark
    // after it. The mark is never cleared: linkLost is stronger.
    private volatile long lastHeard = System.nanoTime();
    private volatile boolean proven;
    // Counted down by linkLost too, after its own mark.
    private final CountDownLatch provenOrLost = new CountDownLatch(1);

    private final CountDownLatch lost = new CountDownLatch(1);

    private Requests(ConcurrentMap<String, WaitingRequest> empty) {
      this.waiting = empty;
    }

    /**
     * Takes a place. Never waits.
     *
     * @param sender the connection these requests belong to
     * @return empty if none is free, the connection has not answered an echo yet, or it has ended
     */
    Optional<Place> tryAcquire(Sender sender) {
      return tryAcquire(places, sender);
    }

    /** The same for the place that only a reversal advice may take. */
    Optional<Place> tryAcquireAdvice(Sender sender) {
      return tryAcquire(advicePlaces, sender);
    }

    private Optional<Place> tryAcquire(Semaphore from, Sender sender) {
      if (!proven || linkLost || !from.tryAcquire()) {
        return Optional.empty();
      }
      Optional<Place> taken = Optional.empty();
      try {
        taken = Optional.of(new Place(this, from, sender));
        return taken;
      } finally {
        // Out of memory: nobody holds the place, so nobody else would give it back. There is only
        // one for the advices.
        if (taken.isEmpty()) {
          from.release();
        }
      }
    }

    /** Remembers an echo that is about to be sent, so that its answer is known. */
    void expectAnswerTo(IsoMessage sentEcho) {
      echoes.updateAndGet(before -> {
        List<IsoMessage> after = new ArrayList<>(before);
        after.add(sentEcho);
        return List.copyOf(
            after.subList(Math.max(0, after.size() - ECHOES_REMEMBERED), after.size()));
      });
    }

    /**
     * When a response last matched, as {@link System#nanoTime()}; before the first one, when the
     * connection was made.
     */
    long lastHeard() {
      return lastHeard;
    }

    /** Whether an echo was answered on this connection. It stays true after the end. */
    boolean isProven() {
      return proven;
    }

    /**
     * Waits until the first echo is answered or the link is lost. {@link #isProven()} tells which.
     *
     * @return false if neither happened in that time
     */
    boolean awaitProvenOrLost(long nanos) throws InterruptedException {
      return provenOrLost.await(nanos, NANOSECONDS);
    }

    /**
     * Waits until the link is lost.
     *
     * @return false if it was not in that time
     */
    boolean awaitLost(long nanos) throws InterruptedException {
      return lost.await(nanos, NANOSECONDS);
    }

    /**
     * Gives a valid response to the request it answers. For the connection's reader thread; it does
     * not block.
     */
    Match match(IsoMessage response) {
      boolean toAnEcho = response.mti() == Mti.NETWORK_RESPONSE;
      Match match = toAnEcho ? matchEcho(response) : matchRequest(response);
      if (match instanceof Match.Matched) {
        lastHeard = System.nanoTime();
        lastMatch = Optional.of(clock.instant());
        if (toAnEcho && !proven) {
          proven = true;
          provenOrLost.countDown();
        }
      }
      return match;
    }

    private Match matchRequest(IsoMessage response) {
      Optional<String> stan = response.get(Field.STAN);
      if (stan.isEmpty()) {
        return new Match.Unknown();
      }
      WaitingRequest entry = waiting.get(stan.get());
      if (entry == null || !answers(response, entry.sent)) {
        return new Match.Unknown();
      }
      // Compared before the entry is taken out, so that a wrong answer leaves it in place.
      List<Field> differences = differences(entry.sent, response);
      if (!differences.isEmpty()) {
        return new Match.Mismatched(differences);
      }
      boolean handedOver =
          waiting.remove(stan.get(), entry)
              && entry.reply.complete(new IssuerReply.Answered(response));
      return handedOver ? new Match.Matched() : new Match.Unknown();
    }

    /** Ends every wait on this connection, now and from now on. Can be called more than once. */
    void linkLost() {
      linkLost = true;
      waiting.forEach((stan, entry) -> {
        if (waiting.remove(stan, entry)) {
          entry.reply.complete(new NoAnswer(Reason.LINK_LOST));
        }
      });
      provenOrLost.countDown();
      lost.countDown();
    }

    int waiting() {
      return waiting.size();
    }

    private void countTimeout(Semaphore takenFrom) {
      (takenFrom.equals(places) ? timeouts : adviceTimeouts).increment();
    }

    /** Purchases only. An advice has no one waiting for it. */
    private void timeAnswer(Semaphore takenFrom, long nanos) {
      if (takenFrom.equals(places)) {
        answerTimes.accept(nanos);
      }
    }

    private Match matchEcho(IsoMessage response) {
      Optional<IsoMessage> sent =
          echoes.get().stream()
              .filter(echo -> echo.get(Field.STAN).equals(response.get(Field.STAN)))
              .findFirst();
      if (sent.isEmpty()) {
        return new Match.Unknown();
      }
      List<Field> differences = differences(sent.get(), response);
      if (!differences.isEmpty()) {
        return new Match.Mismatched(differences);
      }
      echoes.updateAndGet(
          before -> before.stream().filter(echo -> !echo.equals(sent.get())).toList());
      return new Match.Matched();
    }
  }

  /**
   * One of the issuer's places, for one request. Whoever holds it closes it in the end; closing it
   * twice does nothing.
   */
  static final class Place implements AutoCloseable {

    private final Requests requests;
    private final Semaphore takenFrom;
    private final Sender sender;
    private final AtomicBoolean used = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    private Place(Requests requests, Semaphore takenFrom, Sender sender) {
      this.requests = requests;
      this.takenFrom = takenFrom;
      this.sender = sender;
    }

    /**
     * Sends a request and waits for its answer. Blocks for at most {@code timeout} after the send.
     * The connection is the one the place was taken on, also if the link has a new one by now.
     *
     * @param request exactly the message for the issuer; its answer is compared with it
     * @throws InterruptedException also after the request was sent. The caller must assume that it
     *     was, and the same for an exception that is not expected
     * @throws IllegalStateException if the place was used before or is closed
     */
    IssuerReply exchange(IsoMessage request, Duration timeout) throws InterruptedException {
      if (closed.get() || !used.compareAndSet(false, true)) {
        throw new IllegalStateException("a place is for one request");
      }
      if (Thread.interrupted()) {
        // At shutdown: don't send what nobody will wait for.
        throw new InterruptedException();
      }
      String stan = request.get(Field.STAN).orElseThrow();
      WaitingRequest entry = new WaitingRequest(request);
      if (requests.waiting.putIfAbsent(stan, entry) != null) {
        return new IssuerReply.StanInUse();
      }
      try {
        long start = System.nanoTime();
        // Read after the entry is in the map: see the field.
        if (requests.linkLost || sender.send(request) == SendResult.NOT_SENT) {
          return new IssuerReply.NotSent();
        }
        IssuerReply reply = await(entry.reply, timeout);
        if (reply instanceof NoAnswer(Reason reason) && reason == Reason.TIMEOUT) {
          requests.countTimeout(takenFrom);
        } else if (reply instanceof IssuerReply.Answered) {
          requests.timeAnswer(takenFrom, System.nanoTime() - start);
        }
        return reply;
      } finally {
        requests.waiting.remove(stan, entry);
      }
    }

    private static IssuerReply await(CompletableFuture<IssuerReply> reply, Duration timeout)
        throws InterruptedException {
      try {
        return reply.get(timeout.toNanos(), NANOSECONDS);
      } catch (TimeoutException e) {
        // The answer may come at this moment. Only one of the two completes the reply, and that
        // decides for both sides.
        IssuerReply givenUp = new NoAnswer(Reason.TIMEOUT);
        return reply.complete(givenUp) ? givenUp : reply.getNow(givenUp);
      } catch (ExecutionException e) {
        throw new IllegalStateException("a reply is never completed with an exception", e);
      }
    }

    @Override
    public void close() {
      if (closed.compareAndSet(false, true)) {
        takenFrom.release();
      }
    }
  }
}
