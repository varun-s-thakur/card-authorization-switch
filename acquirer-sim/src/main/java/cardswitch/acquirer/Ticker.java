package cardswitch.acquirer;

import java.time.Duration;

/**
 * The time that a load run is measured with. It only moves forward, as {@link System#nanoTime()}
 * does; only differences of two readings mean anything. A test gives its own.
 */
interface Ticker {

  Ticker SYSTEM =
      new Ticker() {
        @Override
        public long nanos() {
          return System.nanoTime();
        }

        @Override
        public void sleepUntil(long deadline) throws InterruptedException {
          long left = deadline - System.nanoTime();
          while (left > 0) {
            Thread.sleep(Duration.ofNanos(left));
            left = deadline - System.nanoTime();
          }
        }
      };

  long nanos();

  /** Returns when {@link #nanos()} has reached the deadline, at once if it already has. */
  void sleepUntil(long deadline) throws InterruptedException;
}
