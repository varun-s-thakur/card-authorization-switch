package cardswitch.server.journal;

/** What {@link SafStore#claim} found. Only {@link Claimed} allows an advice to go out. */
public sealed interface ClaimResult {

  /** Committed: the attempt is counted, and the next one is a lease away. */
  record Claimed(Advice advice) implements ClaimResult {}

  /** No advice of this issuer is due. */
  record NothingDue() implements ClaimResult {}

  /** It failed, or the outcome is unknown. An advice may have lost one attempt by it. */
  record Failed() implements ClaimResult {}
}
