package cardswitch.server;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The threads of the connections: a virtual thread for each reader and a platform thread for each
 * writer.
 *
 * <p>The two threads of one socket must not both be virtual. On Windows, a virtual thread waiting
 * to write can then miss its wake-up while another waits to read, and stay there although the peer
 * is reading (JDK-8334574). See docs/design.md section 15.
 */
final class ConnectionThreads {

  private final ExecutorService virtual =
      Executors.newThreadPerTaskExecutor(Thread.ofVirtual().factory());
  // One thread for each open connection, and connections are capped.
  private final ExecutorService platform =
      Executors.newThreadPerTaskExecutor(Thread.ofPlatform().daemon(true).factory());

  /** Starts a task that waits on a socket in one direction only, or not on a socket at all. */
  void start(Runnable task) {
    virtual.execute(task);
  }

  void startWriter(Runnable writer) {
    platform.execute(writer);
  }

  /** No more tasks; the running ones go on. */
  void shutdown() {
    virtual.shutdown();
    platform.shutdown();
  }

  /**
   * Waits for every task to end, {@code nanos} at most for all of them together. Call {@link
   * #shutdown()} first.
   *
   * @return false if a thread is left
   */
  boolean awaitTermination(long nanos) throws InterruptedException {
    long deadline = System.nanoTime() + nanos;
    return virtual.awaitTermination(nanos, NANOSECONDS)
        && platform.awaitTermination(deadline - System.nanoTime(), NANOSECONDS);
  }

  boolean isTerminated() {
    return virtual.isTerminated() && platform.isTerminated();
  }
}
