package cardswitch.server.journal;

/** What {@link DeadLetters#requeue} did. */
public sealed interface RequeueResult {

  /** Committed: the advice is due at once. */
  record Queued() implements RequeueResult {}

  /**
   * There is an advice, but it is no dead letter. Nothing has changed.
   *
   * @param state what it is
   */
  record OtherState(String state) implements RequeueResult {}

  /** No authorization has this id, or it has no advice. */
  record NoAdvice() implements RequeueResult {}
}
