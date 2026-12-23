package cardswitch.server;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class WriteWatchdogTest {

  @Test
  void writeStillRunningAtItsDeadline_isEnded() throws InterruptedException {
    CountDownLatch expired = new CountDownLatch(1);
    try (WriteWatchdog watchdog = new WriteWatchdog(Duration.ofMillis(20))) {
      WriteWatchdog.Watch watch = watchdog.watch(expired::countDown);

      assertThat(expired.await(10, SECONDS)).isTrue();
      watch.finished();
    }
  }

  @Test
  void taskThatFiresAfterTheWriteReturned_doesNothing() {
    AtomicBoolean expired = new AtomicBoolean();
    try (WriteWatchdog watchdog = new WriteWatchdog(Duration.ofMinutes(1))) {
      WriteWatchdog.Watch watch = watchdog.watch(() -> expired.set(true));

      watch.finished();
      watch.expire();

      assertThat(expired).isFalse();
    }
  }

  @Test
  void finishedWrites_leaveNoTaskBehind() {
    try (WriteWatchdog watchdog = new WriteWatchdog(Duration.ofMinutes(1))) {
      for (int i = 0; i < 100; i++) {
        watchdog.watch(() -> {}).finished();
      }

      assertThat(watchdog.pending()).isZero();
    }
  }

  @Test
  void close_endsTheThread() {
    WriteWatchdog watchdog = new WriteWatchdog(Duration.ofMinutes(1));
    watchdog.watch(() -> {});

    watchdog.close();

    assertThat(watchdog.isTerminated()).isTrue();
  }
}
