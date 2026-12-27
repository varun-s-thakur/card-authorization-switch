package cardswitch.acquirer;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

import cardswitch.iso.DecodeResult;
import cardswitch.iso.Field;
import cardswitch.iso.IsoCodec;
import cardswitch.iso.IsoMessage;
import cardswitch.iso.Pan;
import java.io.IOException;
import java.io.PrintStream;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * One connection of a load run (docs/design.md section 38). A platform thread runs {@link #send},
 * which follows the schedule, another thread runs {@link #receive}, and the thread of the run calls
 * {@link #expire}, {@link #closeIfWriteIsStuck} and {@link #close}.
 *
 * <p>A request that waits for its answer has an entry in a map and holds one of a fixed number of
 * places. Whoever removes the entry, the reader for an answer, the run for a timeout or whoever
 * finds the connection closed, counts the request and gives the place back, so each request is
 * counted once.
 */
final class LoadConnection {

  /** How long the reader waits for a message. A run is shorter, and closing the socket ends it. */
  private static final Duration READ_WAIT = Duration.ofDays(1);

  /** How often a sender that waits for a place looks whether to give up. */
  private static final long PLACE_LOOK_MILLIS = 100;

  private static final long NOT_WRITING = Long.MIN_VALUE;

  /**
   * What every connection of a run shares.
   *
   * @param start when request 0 is due, on the ticker
   * @param firstStan the trace number of request 0
   */
  record Shared(
      LoadPlan plan,
      long start,
      int firstStan,
      List<Pan> cards,
      long amount,
      Clock clock,
      Ticker ticker,
      LoadTally tally,
      PrintStream out) {}

  private record Waiting(IsoMessage request, long due, long sent, boolean measured) {}

  private final int number;
  private final SwitchClient socket;
  private final Shared run;
  private final Semaphore places;
  private final Map<String, Waiting> waiting = new ConcurrentHashMap<>();

  /**
   * Held to add an entry and to close, so that no entry is added after the last look. Lock order:
   * this one, then the tally's.
   */
  private final Object closing = new Object();

  private volatile boolean closed;
  private volatile long writeStarted = NOT_WRITING;

  /**
   * @param number which connection this is, from 0
   * @param mostWaiting how many requests may wait for an answer at once
   */
  LoadConnection(int number, SwitchClient socket, Shared run, int mostWaiting) {
    this.number = number;
    this.socket = socket;
    this.run = run;
    this.places = new Semaphore(mostWaiting);
  }

  /**
   * Sends the requests of this connection, each at its time or, if that has passed, at once.
   * Returns when all are sent, the connection is closed or the plan's last send has passed.
   */
  void send() {
    LoadPlan plan = run.plan();
    long stopAt = run.start() + plan.lastSend().toNanos();
    try {
      for (long request = number; request < plan.requests(); request += plan.connections()) {
        boolean measured = plan.measured(request);
        long due = run.start() + plan.dueAfter(request);
        if (!takePlace(measured, due, stopAt)) {
          return;
        }
        run.ticker().sleepUntil(due);
        if (closed || run.ticker().nanos() - stopAt > 0 || !write(request, due, measured)) {
          return;
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** Reads answers until the connection closes. */
  void receive() {
    try {
      Optional<byte[]> frame = socket.next(READ_WAIT);
      while (frame.isPresent()) {
        answer(IsoCodec.decode(frame.get()));
        frame = socket.next(READ_WAIT);
      }
      lose("closed by the switch");
    } catch (IOException e) {
      // After close(), this is how the read ends, and lose says nothing then.
      lose("broken: " + e.getMessage());
    }
  }

  /** Counts the requests that have waited longer than the answer timeout. */
  void expire(long now) {
    long timeout = run.plan().answerTimeout().toNanos();
    waiting.forEach((key, request) -> {
      if (now - request.sent() > timeout && waiting.remove(key, request)) {
        run.tally().timedOut(request.measured());
        places.release();
      }
    });
  }

  /** Closes the connection if a write has not returned within the limit. */
  void closeIfWriteIsStuck(long now, Duration limit) {
    long started = writeStarted;
    if (started != NOT_WRITING && now - started > limit.toNanos()) {
      lose("closed, as a write did not end within " + limit.toMillis() + " ms");
    }
  }

  /** True when no request of this connection waits for an answer. */
  boolean idle() {
    return waiting.isEmpty();
  }

  /** Closes the connection at the end of the run. A request that still waits counts as lost. */
  void close() {
    lose("");
  }

  private boolean takePlace(boolean measured, long due, long stopAt) throws InterruptedException {
    if (places.tryAcquire()) {
      return true;
    }
    while (!places.tryAcquire(PLACE_LOOK_MILLIS, MILLISECONDS)) {
      if (closed || run.ticker().nanos() - stopAt > 0) {
        return false;
      }
    }
    // Only a place that came after the request was due has held it up.
    if (run.ticker().nanos() - due > 0) {
      run.tally().waitedForAPlace(measured);
    }
    return true;
  }

  /** Returns false if the connection can't be used any more. */
  private boolean write(long number, long due, boolean measured) {
    String stan =
        String.format(Locale.ROOT, "%06d", (run.firstStan() - 1 + number) % StanCounter.LAST + 1);
    IsoMessage request =
        AuthorizationClient.request(
            run.cards().get((int) (number % run.cards().size())),
            run.amount(),
            stan,
            String.format(Locale.ROOT, "SIM%09d", number + 1),
            run.clock().instant());
    String key = key(request);
    Waiting entry;
    long begin;
    synchronized (closing) {
      if (closed) {
        return false;
      }
      // Read here, so that the lag holds what it took to build the request, and the write does not.
      begin = run.ticker().nanos();
      entry = new Waiting(request, due, begin, measured);
      // Before the write: the answer may come before it returns.
      waiting.put(key, entry);
      run.tally().sent(measured, begin - due);
    }
    writeStarted = begin;
    try {
      socket.send(request);
    } catch (IOException e) {
      if (waiting.remove(key, entry)) {
        run.tally().notSentAfterAll(measured);
      }
      lose("broken: " + e.getMessage());
      return false;
    } finally {
      writeStarted = NOT_WRITING;
      // Also for a write that failed: a long one tells why the sends after it were late.
      run.tally().wrote(measured, run.ticker().nanos() - begin);
    }
    return true;
  }

  private void answer(DecodeResult result) {
    if (result instanceof DecodeResult.Valid(IsoMessage answer)) {
      String key = key(answer);
      Waiting request = waiting.get(key);
      if (request != null
          && SwitchClient.matches(request.request(), answer)
          && waiting.remove(key, request)) {
        long now = run.ticker().nanos();
        if (now - request.sent() > run.plan().answerTimeout().toNanos()) {
          run.tally().timedOut(request.measured());
        } else {
          run.tally()
              .answered(
                  request.measured(),
                  answer.get(Field.RESPONSE_CODE).orElse("none"),
                  now - request.due(),
                  now);
        }
        // After the count, so that the sender does not go on before the answer has its time.
        places.release();
        return;
      }
    }
    run.tally().unmatched();
  }

  /** Closes the socket, once, and counts what still waits. An empty reason is not printed. */
  private void lose(String reason) {
    synchronized (closing) {
      if (closed) {
        return;
      }
      closed = true;
    }
    if (!reason.isEmpty()) {
      run.out().println("connection " + (number + 1) + " " + reason);
    }
    waiting.forEach((key, request) -> {
      if (waiting.remove(key, request)) {
        run.tally().lost(request.measured());
        places.release();
      }
    });
    try {
      socket.close();
    } catch (IOException e) {
      run.out().println("connection " + (number + 1) + " close failed: " + e.getMessage());
    }
  }

  /** The trace number alone comes round again, but not within the same second. */
  private static String key(IsoMessage message) {
    return message.get(Field.TRANSMISSION_DATE_TIME).orElse("")
        + message.get(Field.STAN).orElse("");
  }
}
