package cardswitch.server;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.time.Duration;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One platform thread that ends what takes too long. A socket has a read timeout but no write
 * timeout, so this thread closes the socket of a write that has not returned in time, which makes
 * the write fail. It also keeps the drain deadline of an orderly close.
 */
public final class WriteWatchdog implements AutoCloseable {

  /** How long {@link #close()} waits for the thread. Its tasks only close sockets. */
  private static final Duration STOP_WAIT = Duration.ofSeconds(1);

  private final Duration writeTimeout;
  // The queue has no cap of its own. A connection has at most one write and one
  // drain deadline in
  // it, and connections are capped.
  private final ScheduledThreadPoolExecutor timer;

  WriteWatchdog(Duration writeTimeout) {
    this.writeTimeout = writeTimeout;
    this.timer =
        new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().name("write-watchdog").daemon(true).factory());
    // Nearly every task is cancelled long before it is due; without this they would
    // pile up.
    timer.setRemoveOnCancelPolicy(true);
  }

  /** Starts the clock on one write. The caller calls {@link Watch#finished()} when it returns. */
  Watch watch(Runnable onExpired) {
    Watch watch = new Watch(onExpired);
    watch.task = timer.schedule(watch::expire, writeTimeout.toNanos(), NANOSECONDS);
    return watch;
  }

  /** Runs a task once, after a delay, unless it is cancelled. The task must not block. */
  ScheduledFuture<?> schedule(Runnable task, Duration delay) {
    return timer.schedule(task, delay.toNanos(), NANOSECONDS);
  }

  /** Tasks scheduled and neither run nor cancelled. */
  int pending() {
    return timer.getQueue().size();
  }

  boolean isTerminated() {
    return timer.isTerminated();
  }

  /** Drops what has not run yet. Waits at most a second for the thread to end. */
  @Override
  public void close() {
    timer.shutdownNow();
    try {
      if (!timer.awaitTermination(STOP_WAIT.toNanos(), NANOSECONDS)) {
        System.getLogger(WriteWatchdog.class.getName())
            .log(System.Logger.Level.ERROR, "event=bug error=watchdog_did_not_stop");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * One write. Whichever comes first wins: its return or its deadline. So a task that fires late
   * does nothing to a connection whose write has returned.
   */
  static final class Watch {

    private final AtomicBoolean running = new AtomicBoolean(true);
    private final Runnable onExpired;
    // Set and read only by the writing thread.
    private ScheduledFuture<?> task;

    private Watch(Runnable onExpired) {
      this.onExpired = onExpired;
    }

    void finished() {
      if (running.compareAndSet(true, false)) {
        task.cancel(false);
      }
    }

    void expire() {
      if (running.compareAndSet(true, false)) {
        onExpired.run();
      }
    }
  }
}
