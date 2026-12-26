package cardswitch.server;

import java.time.Duration;
import java.util.function.DoubleSupplier;

/**
 * How long the link to one issuer waits between two connections (docs/design.md section 35): each
 * pause is twice the one before, up to a limit, and starts small again once the issuer was up for a
 * while. A random part on top keeps links that broke together from coming back together. It is only
 * ever added, because the shortest pause is what keeps two connections apart. For one thread.
 */
final class ReconnectPauses {

  /** The largest random part, of the pause itself. */
  private static final double LARGEST_EXTRA = 0.25;

  private final Duration first;
  private final Duration longest;
  private final Duration steadyAfter;
  private final DoubleSupplier random;
  private Duration next;

  /**
   * @param random from 0 to below 1
   */
  ReconnectPauses(Duration first, Duration longest, Duration steadyAfter, DoubleSupplier random) {
    this.first = first;
    this.longest = longest;
    this.steadyAfter = steadyAfter;
    this.random = random;
    this.next = first;
  }

  /** Tells how long the issuer was up on the connection that has just ended. */
  void wasUpFor(Duration time) {
    if (time.compareTo(steadyAfter) >= 0) {
      next = first;
    }
  }

  /** The pause to make now. The one after it will be longer. */
  Duration next() {
    Duration pause = next;
    Duration doubled = pause.multipliedBy(2);
    next = doubled.compareTo(longest) < 0 ? doubled : longest;
    return pause.plusNanos((long) (pause.toNanos() * LARGEST_EXTRA * random.getAsDouble()));
  }
}
