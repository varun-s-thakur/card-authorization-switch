package cardswitch.server;

import static java.lang.System.Logger.Level.ERROR;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** The threads that send the reversal advices, one for each issuer (docs/design.md section 31). */
final class SafWorkers implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(SafWorkers.class.getName());

  /**
   * How long {@link #close()} waits for all of them together. Every wait of a worker ends with an
   * interrupt, so this is not reached unless something is wrong.
   */
  private static final Duration STOP_WAIT = Duration.ofMillis(500);

  // As many as there are issuers. Not changed after start().
  private final List<Thread> threads = new ArrayList<>();

  private SafWorkers() {}

  /** Starts a thread for each worker and returns at once. */
  static SafWorkers start(List<SafWorker> workers) {
    SafWorkers started = new SafWorkers();
    boolean complete = false;
    try {
      for (SafWorker worker : workers) {
        started.threads.add(Thread.ofVirtual().name(worker.threadName()).start(worker));
      }
      complete = true;
      return started;
    } finally {
      if (!complete) {
        started.close();
      }
    }
  }

  /** Interrupts every worker and waits for them. An advice in hand stays in the database. */
  @Override
  public void close() {
    threads.forEach(Thread::interrupt);
    long deadline = System.nanoTime() + STOP_WAIT.toNanos();
    try {
      for (Thread thread : threads) {
        if (!thread.join(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())))) {
          LOG.log(ERROR, "event=bug error=saf_worker_left_at_shutdown thread=" + thread.getName());
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** True once no worker is left. */
  boolean isTerminated() {
    return threads.stream().noneMatch(Thread::isAlive);
  }
}
