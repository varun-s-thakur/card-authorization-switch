package cardswitch.server.journal;

/** What became of storing an {@code 0400}. Only {@link Stored} allows an answer to go out. */
public sealed interface ReversalResult {

  /** Committed, with everything that the state of the original asked for. */
  record Stored() implements ReversalResult {}

  /**
   * Nothing has changed, because the original has moved on or has appeared. Whoever looks again
   * finds the new state.
   */
  record LostRace() implements ReversalResult {}

  /**
   * Nothing has changed, because an {@code 0400} with this key has been stored since the look. The
   * original of this one may be another, which nobody has touched.
   */
  record KeyTaken() implements ReversalResult {}

  /** It failed, or the outcome is unknown. */
  record Failed() implements ReversalResult {}
}
