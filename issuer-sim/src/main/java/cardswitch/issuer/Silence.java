package cardswitch.issuer;

/**
 * Whether answers are being lost. An answer goes out only if there was no silence at any time since
 * its request was read, so one that waits through a whole silence is lost too.
 */
final class Silence {

  // Goes up when a silence starts and when it ends, so it is odd during one. Written by one thread
  // at a time: IssuerSim changes it under its lock.
  private volatile long turns;

  /** Starts or ends a silence; does nothing if that is how it is already. */
  void set(boolean silent) {
    long now = turns;
    if (isSilent(now) != silent) {
      turns = now + 1;
    }
  }

  /** To be taken when a request is read, and given to {@link #hasBeenSince}. */
  long mark() {
    return turns;
  }

  /** True if it is silent now, or was at the mark or at any time after it. */
  boolean hasBeenSince(long mark) {
    return isSilent(mark) || turns != mark;
  }

  private static boolean isSilent(long turns) {
    return turns % 2 != 0;
  }
}
