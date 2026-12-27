package cardswitch.server.journal;

/** What {@link SafStore#refuse} made of an issuer's refusal. */
public sealed interface RefusalResult {

  /** Counted. The advice stays in the queue and is due again after its pause. */
  record Counted() implements RefusalResult {}

  /**
   * That was one too many: the advice waits for a person.
   *
   * @param refusals how often the issuer has refused it
   */
  record DeadLetter(int refusals) implements RefusalResult {}

  /** The advice was no longer in this attempt, and is as it was. */
  record LostRace() implements RefusalResult {}

  /** It failed, or the outcome is unknown. The refusal may not be counted. */
  record Failed() implements RefusalResult {}
}
