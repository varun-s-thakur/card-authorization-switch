package cardswitch.acquirer;

import static java.util.concurrent.TimeUnit.SECONDS;

import java.time.Duration;

/**
 * The fixed schedule of a load run (docs/design.md section 38). The requests of the run are
 * numbered from 0 over all connections, and request {@code n} is due {@code n / tps} seconds after
 * the start, however long the ones before it took. Connection {@code c} of {@code connections}
 * sends the numbers {@code c}, {@code c + connections} and so on.
 *
 * @param tps requests per second over all connections
 * @param connections how many connections share the schedule
 * @param warmup the first part of the run, which is sent but left out of the figures
 * @param duration the measured part
 * @param answerTimeout how long a request waits for its answer, from when it is sent
 */
record LoadPlan(
    int tps, int connections, Duration warmup, Duration duration, Duration answerTimeout) {

  long warmupRequests() {
    return tps * warmup.toSeconds();
  }

  long measuredRequests() {
    return tps * duration.toSeconds();
  }

  long requests() {
    return warmupRequests() + measuredRequests();
  }

  boolean measured(long number) {
    return number >= warmupRequests();
  }

  /** When request {@code number} is due, in nanoseconds after the start. */
  long dueAfter(long number) {
    return Math.multiplyExact(number, SECONDS.toNanos(1)) / tps;
  }

  /**
   * After this time, from the start, nothing more is sent. A sender that is this far behind sends
   * no longer at the rate asked for, and the run has to end.
   */
  Duration lastSend() {
    return warmup.plus(duration).plus(answerTimeout);
  }
}
