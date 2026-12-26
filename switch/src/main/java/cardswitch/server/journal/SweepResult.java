package cardswitch.server.journal;

/** What one look for rows that were left over has done. */
public sealed interface SweepResult {

  /**
   * Committed.
   *
   * @param rows how many were timed out, each with its reversal advice
   */
  record Swept(int rows) implements SweepResult {}

  /** It failed, or the outcome is unknown. Rows that are still left over are found again. */
  record Failed() implements SweepResult {}
}
