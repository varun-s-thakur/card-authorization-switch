package cardswitch.server;

import static java.lang.System.Logger.Level.ERROR;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import cardswitch.server.journal.IssuerQueue;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;

/**
 * Reads the advice queue at intervals, on a thread of its own, and keeps what it read for the
 * metrics (docs/design.md section 39). So a scrape never waits for the database, and however often
 * it comes it costs the database nothing.
 *
 * <p>After a read that failed, and until the first one, every value is {@code NaN}: an old value
 * would look like a queue that is doing well.
 */
final class AdviceQueueMonitor implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(AdviceQueueMonitor.class.getName());

  private static final Duration STOP_WAIT = Duration.ofMillis(500);

  private final Supplier<Optional<Map<String, IssuerQueue>>> read;
  private final Duration pause;
  private final Thread thread;
  private final CountDownLatch stopping = new CountDownLatch(1);
  private final LongAdder failures = new LongAdder();
  // Unchangeable, and replaced as a whole.
  private volatile Optional<Map<String, IssuerQueue>> latest = Optional.empty();

  private AdviceQueueMonitor(Supplier<Optional<Map<String, IssuerQueue>>> read, Duration pause) {
    this.read = read;
    this.pause = pause;
    this.thread = Thread.ofVirtual().name("metrics-queue").unstarted(this::run);
  }

  /**
   * Starts to read and returns at once.
   *
   * @param read the queue by issuer; empty if it could not be read. It may block, with limits
   */
  static AdviceQueueMonitor start(
      Supplier<Optional<Map<String, IssuerQueue>>> read, Duration pause) {
    AdviceQueueMonitor monitor = new AdviceQueueMonitor(read, pause);
    monitor.thread.start();
    return monitor;
  }

  double pending(String issuerId) {
    return of(issuerId, IssuerQueue::pending);
  }

  double deadLetters(String issuerId) {
    return of(issuerId, IssuerQueue::deadLetters);
  }

  /** How long the oldest pending advice of this issuer has waited by {@code now}; 0 with none. */
  double oldestPendingSeconds(String issuerId, Instant now) {
    return of(
        issuerId,
        queue ->
            queue
                .oldestPending()
                // Not below 0 if the clock was set back.
                .map(since -> Math.max(0, Duration.between(since, now).toMillis()) / 1000.0)
                .orElse(0.0));
  }

  /** Reads that gave nothing, since the start. */
  long failures() {
    return failures.sum();
  }

  /**
   * Stops reading. A read under way is not interrupted, as that would break its connection; it has
   * limits of its own, and this waits for it for half a second at most.
   */
  @Override
  public void close() {
    stopping.countDown();
    try {
      // A read that takes longer is left behind: it changes nothing.
      var _ = thread.join(STOP_WAIT);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** True once the thread has ended. */
  boolean isTerminated() {
    return !thread.isAlive();
  }

  private double of(String issuerId, ToDoubleFunction<IssuerQueue> value) {
    return latest
        .map(queues -> value.applyAsDouble(queues.getOrDefault(issuerId, IssuerQueue.EMPTY)))
        .orElse(Double.NaN);
  }

  private void run() {
    try {
      do {
        readOnce();
      } while (!stopping.await(pause.toNanos(), NANOSECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void readOnce() {
    Optional<Map<String, IssuerQueue>> queues = Optional.empty();
    Optional<Throwable> fault = Optional.empty();
    try {
      queues = read.get();
    } catch (RuntimeException | Error e) {
      // Nobody starts this thread again, and its last values would stand for good.
      fault = Optional.of(e);
    }
    if (queues.isEmpty()) {
      failures.increment();
    }
    latest = queues;
    // Last: if the line can't be written either, the values are right by now.
    fault.ifPresent(AdviceQueueMonitor::logFault);
  }

  private static void logFault(Throwable fault) {
    try {
      LOG.log(ERROR, "event=bug error=" + fault.getClass().getName() + " in=metrics_queue");
    } catch (RuntimeException | Error _) {
      // Out of memory, most likely. The thread matters more than the line.
    }
  }
}
