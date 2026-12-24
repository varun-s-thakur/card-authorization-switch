package cardswitch.server;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The threads of the connections: a virtual thread for each reader and for each message that is
 * worked on, and a platform thread for each writer.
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
  // Apart from the others, as it is interrupted at shutdown. Each connection caps its own share,
  // and
  // the listener counts a connection until its work has ended.
  private final ExecutorService work =
      Executors.newThreadPerTaskExecutor(Thread.ofVirtual().factory());

  /** Starts a task that waits on a socket in one direction only, or not on a socket at all. */
  void start(Runnable task) {
    virtual.execute(task);
  }

  void startWriter(Runnable writer) {
    platform.execute(writer);
  }

  /**
   * Starts the work on one message, which may wait for anything that ends by an interrupt.
   *
   * @throws java.util.concurrent.RejectedExecutionException after {@link #shutdown()}
   */
  void startWork(Runnable task) {
    work.execute(task);
  }

  /** No more tasks; the running ones go on. */
  void shutdown() {
    shutdownConnections();
    work.shutdown();
  }

  /** No more readers and writers; those that run go on and can still start work. */
  void shutdownConnections() {
    virtual.shutdown();
    platform.shutdown();
  }

  /** No more work, and an interrupt for what is still running. */
  void interruptWork() {
    // Every task has a thread from the start, so none is left waiting.
    var _ = work.shutdownNow();
  }

  /**
   * Waits for every task to end, {@code nanos} at most for all of them together. Call {@link
   * #shutdown()} first.
   *
   * @return false if a thread is left
   */
  boolean awaitTermination(long nanos) throws InterruptedException {
    long deadline = System.nanoTime() + nanos;
    return awaitConnections(nanos) && awaitWork(deadline - System.nanoTime());
  }

  /** The same for the readers and writers only, after {@link #shutdownConnections()}. */
  boolean awaitConnections(long nanos) throws InterruptedException {
    long deadline = System.nanoTime() + nanos;
    return virtual.awaitTermination(nanos, NANOSECONDS)
        && platform.awaitTermination(deadline - System.nanoTime(), NANOSECONDS);
  }

  /** The same for the work only. */
  boolean awaitWork(long nanos) throws InterruptedException {
    return work.awaitTermination(nanos, NANOSECONDS);
  }

  boolean isTerminated() {
    return virtual.isTerminated() && platform.isTerminated() && work.isTerminated();
  }
}
