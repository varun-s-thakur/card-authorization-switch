package cardswitch.server.journal;

import java.util.Optional;

/** What became of a new row. Only {@link Inserted} allows a message to go out. */
public sealed interface InsertResult {

  /**
   * Committed.
   *
   * @param issuerStan the switch's own trace number, if the row was inserted as forwarded
   */
  record Inserted(long id, Optional<String> issuerStan) implements InsertResult {}

  /** The journal already has this request. Nothing was added. */
  record Duplicate() implements InsertResult {}

  /** It failed, or the outcome is unknown. */
  record Failed() implements InsertResult {}
}
