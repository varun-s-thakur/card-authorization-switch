package cardswitch.server;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import cardswitch.server.journal.IssuerQueue;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** What the metrics of the queue say (docs/design.md section 39), with a queue the test sets. */
@Timeout(60)
class AdviceQueueMonitorTest {

  private static final Duration OFTEN = Duration.ofMillis(2);
  private static final Instant QUEUED = Instant.parse("2026-12-27T10:00:00Z");

  private static final Map<String, IssuerQueue> WAITING =
      Map.of("BANK_A", new IssuerQueue(3, 2, Optional.of(QUEUED)));

  private AdviceQueueMonitor monitor;

  @AfterEach
  void close() {
    monitor.close();
    Await.until("the thread to end", monitor::isTerminated);
  }

  private void start(Supplier<Optional<Map<String, IssuerQueue>>> read) {
    monitor = AdviceQueueMonitor.start(read, OFTEN);
  }

  @Test
  void beforeTheFirstRead_nothingIsKnown() {
    CountDownLatch release = new CountDownLatch(1);
    start(() -> {
      try {
        assertThat(release.await(30, SECONDS)).isTrue();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return Optional.of(WAITING);
    });

    assertThat(monitor.pending("BANK_A")).isNaN();
    assertThat(monitor.deadLetters("BANK_A")).isNaN();
    assertThat(monitor.oldestPendingSeconds("BANK_A", QUEUED)).isNaN();
    release.countDown();
  }

  @Test
  void whatWasRead_isWhatIsSaid_andAnIssuerWithNothingOpenHasZero() {
    start(() -> Optional.of(WAITING));
    Await.until("the first read", () -> !Double.isNaN(monitor.pending("BANK_A")));

    assertThat(monitor.pending("BANK_A")).isEqualTo(3);
    assertThat(monitor.deadLetters("BANK_A")).isEqualTo(2);
    assertThat(monitor.pending("BANK_B")).isZero();
    assertThat(monitor.deadLetters("BANK_B")).isZero();
    assertThat(monitor.oldestPendingSeconds("BANK_B", QUEUED)).isZero();
  }

  @Test
  void theAgeOfTheOldest_isTakenWhenItIsAsked_andNeverBelowZero() {
    start(() -> Optional.of(WAITING));
    Await.until("the first read", () -> !Double.isNaN(monitor.pending("BANK_A")));

    assertThat(monitor.oldestPendingSeconds("BANK_A", QUEUED.plusMillis(90_500))).isEqualTo(90.5);
    assertThat(monitor.oldestPendingSeconds("BANK_A", QUEUED.minusSeconds(60))).isZero();
  }

  @Test
  void afterAReadThatFailed_nothingIsKnownUntilOneWorks() {
    AtomicReference<Optional<Map<String, IssuerQueue>>> next =
        new AtomicReference<>(Optional.of(WAITING));
    start(next::get);
    Await.until("the first read", () -> monitor.pending("BANK_A") == 3);
    assertThat(monitor.failures()).isZero();

    next.set(Optional.empty());
    Await.until("the failed read", () -> Double.isNaN(monitor.pending("BANK_A")));
    assertThat(monitor.failures()).isPositive();

    next.set(Optional.of(WAITING));
    Await.until("the next good read", () -> monitor.pending("BANK_A") == 3);
  }

  /** As when memory runs out: the line about the fault is the next thing to fail. */
  @Test
  void aFaultThatCantEvenBeLogged_leavesNoOldValues_andTheThreadGoesOn() {
    AtomicReference<Boolean> broken = new AtomicReference<>(false);
    Logger logger = Logger.getLogger(AdviceQueueMonitor.class.getName());
    Handler failing =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            throw new AssertionError("by the test");
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    logger.addHandler(failing);
    try {
      start(() -> {
        if (broken.get()) {
          throw new IllegalStateException("by the test");
        }
        return Optional.of(WAITING);
      });
      Await.until("the first read", () -> monitor.pending("BANK_A") == 3);

      broken.set(true);
      Await.until("the values to be unknown", () -> Double.isNaN(monitor.pending("BANK_A")));
      assertThat(monitor.failures()).isPositive();

      broken.set(false);
      Await.until("a good read", () -> monitor.pending("BANK_A") == 3);
    } finally {
      logger.removeHandler(failing);
    }
  }

  @Test
  void aReadThatThrows_isABug_andTheNextOneRuns() {
    AtomicReference<Boolean> broken = new AtomicReference<>(true);
    try (Logs logs = Logs.of(AdviceQueueMonitor.class)) {
      start(() -> {
        if (broken.get()) {
          throw new IllegalStateException("by the test");
        }
        return Optional.of(WAITING);
      });
      Await.until("the fault", () -> !logs.lines(Level.SEVERE, "event=bug").isEmpty());
      assertThat(monitor.pending("BANK_A")).isNaN();

      broken.set(false);
      Await.until("a good read", () -> monitor.pending("BANK_A") == 3);
    }
  }
}
