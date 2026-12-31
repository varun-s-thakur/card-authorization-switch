package cardswitch.admin;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** The reader and the places, with sources that count. */
@Timeout(30)
class StreamsTest {

  private static final Duration NEVER_AGAIN = Duration.ofHours(1);
  private static final Duration SOON = Duration.ofMillis(20);

  private final AtomicInteger snapshots = new AtomicInteger();
  private final AtomicInteger histories = new AtomicInteger();
  private final Semaphore read = new Semaphore(0);
  private Streams streams;

  private Streams start(Duration interval) {
    streams =
        new Streams(
            () -> {
              int n = snapshots.incrementAndGet();
              read.release();
              return ("s" + n + ";").getBytes(UTF_8);
            },
            () -> ("h" + histories.incrementAndGet() + ";").getBytes(UTF_8),
            interval);
    streams.start();
    return streams;
  }

  @AfterEach
  void stop() {
    streams.stop();
  }

  private static String next(Streams.Feed feed) {
    byte[] events = feed.next();
    return events == null ? null : new String(events, UTF_8);
  }

  /** The source waits for the test, or a test that pauses would find a snapshot skipped. */
  @Test
  void aStream_getsTheHistoryFirst_andThenEachSnapshot() {
    Semaphore allowed = new Semaphore(1);
    streams =
        new Streams(
            () -> {
              allowed.acquireUninterruptibly();
              return ("s" + snapshots.incrementAndGet() + ";").getBytes(UTF_8);
            },
            () -> ("h" + histories.incrementAndGet() + ";").getBytes(UTF_8),
            SOON);
    streams.start();

    try (Streams.Feed feed = streams.open().orElseThrow()) {
      assertThat(next(feed)).isEqualTo("h1;s1;");
      allowed.release();
      assertThat(next(feed)).isEqualTo("s2;");
      allowed.release();
      assertThat(next(feed)).isEqualTo("s3;");
    } finally {
      allowed.release(1000);
    }
    assertThat(histories).hasValue(1);
  }

  /** The history of a second stream fails each time; the first one must not notice. */
  @Test
  void aFailingHistory_holdsUpNoSnapshot() {
    streams =
        new Streams(
            () -> ("s" + snapshots.incrementAndGet() + ";").getBytes(UTF_8),
            () -> {
              if (histories.incrementAndGet() > 1) {
                throw new IllegalStateException("a bug");
              }
              return "h;".getBytes(UTF_8);
            },
            SOON);
    streams.start();

    try (Streams.Feed first = streams.open().orElseThrow()) {
      next(first);
      try (Streams.Feed second = streams.open().orElseThrow()) {
        assertThat(second).isNotNull();
        for (int i = 0; i < 5; i++) {
          assertThat(next(first)).matches("s[0-9]+;");
        }
      }
    }
    assertThat(histories.get()).isGreaterThan(1);
  }

  /** A stream that has not taken the second snapshot when the third read fails. */
  @Test
  void aFailedRead_endsNoStreamThatIsBehind() throws Exception {
    Semaphore fourthStarted = new Semaphore(0);
    Semaphore fourthAllowed = new Semaphore(0);
    streams =
        new Streams(
            () -> {
              int n = snapshots.incrementAndGet();
              if (n == 3) {
                throw new IllegalStateException("a bug");
              }
              if (n == 4) {
                fourthStarted.release();
                fourthAllowed.acquireUninterruptibly();
              }
              return ("s" + n + ";").getBytes(UTF_8);
            },
            () -> "h;".getBytes(UTF_8),
            SOON);
    streams.start();

    try (Streams.Feed feed = streams.open().orElseThrow();
        var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      next(feed);
      // The third read has thrown once the fourth has started.
      assertThat(fourthStarted.tryAcquire(10, TimeUnit.SECONDS)).isTrue();
      Future<String> behind = threads.submit(() -> next(feed));

      assertThatThrownBy(() -> behind.get(200, TimeUnit.MILLISECONDS))
          .isInstanceOf(TimeoutException.class);
      fourthAllowed.release(1000);
      assertThat(behind.get(5, TimeUnit.SECONDS)).matches("s[0-9]+;");
    }
  }

  @Test
  void tenStreams_areReadForOnce() throws Exception {
    start(NEVER_AGAIN);

    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<String>> first = new ArrayList<>();
      List<Streams.Feed> feeds = new ArrayList<>();
      for (int i = 0; i < 10; i++) {
        Streams.Feed feed = streams.open().orElseThrow();
        feeds.add(feed);
        first.add(threads.submit(() -> next(feed)));
      }
      for (Future<String> events : first) {
        assertThat(events.get()).isEqualTo("h1;s1;");
      }
      feeds.forEach(Streams.Feed::close);
    }

    assertThat(snapshots).hasValue(1);
    assertThat(histories).hasValue(1);
  }

  @Test
  void aLaterStreamOfTheSameInterval_getsTheLastSnapshot() {
    start(NEVER_AGAIN);
    try (Streams.Feed first = streams.open().orElseThrow()) {
      next(first);
      try (Streams.Feed later = streams.open().orElseThrow()) {
        assertThat(next(later)).isEqualTo("h1;s1;");
      }
    }
    assertThat(snapshots).hasValue(1);
  }

  /** The reader rests; what it read before is not given to the next stream as if it were new. */
  @Test
  void withoutAStream_nothingIsRead() throws InterruptedException {
    start(SOON);
    assertThat(read.tryAcquire(200, TimeUnit.MILLISECONDS)).isFalse();

    Streams.Feed feed = streams.open().orElseThrow();
    next(feed);
    feed.close();
    // A read that was under way may still end. A reader that goes on would never let this loop end.
    while (read.tryAcquire(200, TimeUnit.MILLISECONDS)) {
      read.drainPermits();
    }
    int before = snapshots.get();

    try (Streams.Feed again = streams.open().orElseThrow()) {
      assertThat(next(again)).contains("s" + (before + 1) + ";");
    }
  }

  @Test
  void a20thStreamIsOpened_anda21stIsNot_untilOneCloses() {
    start(NEVER_AGAIN);
    List<Streams.Feed> feeds = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      feeds.add(streams.open().orElseThrow());
    }

    assertThat(streams.open()).isEmpty();
    feeds.getFirst().close();
    feeds.getFirst().close();
    assertThat(streams.count()).isEqualTo(19);
    assertThat(streams.open()).isPresent();
    assertThat(streams.open()).isEmpty();
  }

  @Test
  void aStreamThatFallsBehind_getsTheNewestOnly() throws InterruptedException {
    start(SOON);
    try (Streams.Feed feed = streams.open().orElseThrow()) {
      next(feed);
      read.drainPermits();
      assertThat(read.tryAcquire(5, 10, TimeUnit.SECONDS)).isTrue();

      String events = next(feed);

      assertThat(events).matches("s[0-9]+;");
      assertThat(Integer.parseInt(events.substring(1, events.length() - 1))).isGreaterThan(4);
    }
  }

  @Test
  void stopping_endsAWaitingStream_andRefusesANewOne() throws Exception {
    start(NEVER_AGAIN);
    try (Streams.Feed feed = streams.open().orElseThrow();
        var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      next(feed);
      Future<String> waiting = threads.submit(() -> next(feed));

      streams.stop();

      assertThat(waiting.get(5, TimeUnit.SECONDS)).isNull();
      assertThat(streams.open()).isEmpty();
      assertThat(streams.isRunning()).isFalse();
    }
  }

  static List<Throwable> faults() {
    return List.of(new IllegalStateException("a bug"), new OutOfMemoryError("only in this test"));
  }

  @ParameterizedTest
  @MethodSource("faults")
  void aReadThatThrows_doesNotEndTheReader(Throwable fault) {
    AtomicInteger calls = new AtomicInteger();
    streams =
        new Streams(
            () -> {
              if (calls.incrementAndGet() == 1) {
                if (fault instanceof Error error) {
                  throw error;
                }
                throw (RuntimeException) fault;
              }
              return "s;".getBytes(UTF_8);
            },
            () -> "h;".getBytes(UTF_8),
            SOON);
    streams.start();

    try (Streams.Feed feed = streams.open().orElseThrow()) {
      assertThat(next(feed)).isEqualTo("h;s;");
    }
  }

  /** Out of memory, the log line can fail right after the read did. */
  @Test
  void aLogLineThatThrows_doesNotEndTheReader() {
    AtomicInteger lines = new AtomicInteger();
    // Without Spring the log lines come here.
    Logger log = Logger.getLogger(Streams.class.getName());
    Handler broken =
        new Handler() {
          @Override
          public void publish(LogRecord line) {
            lines.incrementAndGet();
            throw new OutOfMemoryError("only in this test");
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    log.addHandler(broken);
    AtomicInteger calls = new AtomicInteger();
    streams =
        new Streams(
            () -> {
              if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("a bug");
              }
              return "s;".getBytes(UTF_8);
            },
            () -> "h;".getBytes(UTF_8),
            SOON);
    streams.start();

    try (Streams.Feed feed = streams.open().orElseThrow()) {
      assertThat(next(feed)).isEqualTo("h;s;");
      assertThat(lines).hasValue(1);
    } finally {
      log.removeHandler(broken);
    }
  }

  /** Its caller connects again then. Without the limit it would wait for ever. */
  @Test
  void aStreamThatHearsNothing_ends() {
    streams =
        new Streams(
            () -> {
              throw new IllegalStateException("a bug");
            },
            () -> "h;".getBytes(UTF_8),
            SOON,
            Duration.ofMillis(100));
    streams.start();

    try (Streams.Feed feed = streams.open().orElseThrow()) {
      assertThat(next(feed)).isNull();
    }
  }

  @Test
  void anEvent_hasItsNameAndOneDataLine() {
    start(NEVER_AGAIN);

    assertThat(new String(Streams.event("snapshot", "{}".getBytes(UTF_8)), UTF_8))
        .isEqualTo("event: snapshot\ndata: {}\n\n");
  }
}
