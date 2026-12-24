package cardswitch.acquirer;

import java.util.Locale;

/** The trace numbers of field 11: 000001 to 999999, then 000001 again. Not thread-safe. */
public final class StanCounter {

  private static final int LAST = 999_999;

  private int next;

  public StanCounter() {
    this(1);
  }

  /** Starts at a given number, so that a test can reach the wrap. */
  StanCounter(int first) {
    if (first < 1 || first > LAST) {
      throw new IllegalArgumentException("a STAN is 1 to " + LAST);
    }
    this.next = first;
  }

  public String next() {
    String stan = String.format(Locale.ROOT, "%06d", next);
    next = next == LAST ? 1 : next + 1;
    return stan;
  }
}
