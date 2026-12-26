package cardswitch.server.journal;

/** Whether an {@code 0400} with some key was stored before. */
public sealed interface FindReversalResult {

  /**
   * It was.
   *
   * @param original the key of the {@code 0100} that the stored {@code 0400} undid
   */
  record Found(IdempotencyKey original) implements FindReversalResult {}

  record NotFound() implements FindReversalResult {}

  /** The table could not be read. */
  record Failed() implements FindReversalResult {}
}
