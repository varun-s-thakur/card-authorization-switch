package cardswitch.server.journal;

/** What became of a change of state. Only {@link Changed} allows a message to go out. */
public sealed interface ChangeResult {

  /** Committed. */
  record Changed() implements ChangeResult {}

  /** The row was no longer in the expected state, and is as it was. */
  record LostRace() implements ChangeResult {}

  /** It failed, or the outcome is unknown. */
  record Failed() implements ChangeResult {}
}
