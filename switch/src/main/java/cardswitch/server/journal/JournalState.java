package cardswitch.server.journal;

/**
 * The states of an authorization and the changes allowed (docs/design.md sections 21 and 30). A
 * change to {@link #TIMED_OUT} or {@link #REVERSING} always comes with a reversal advice.
 */
public enum JournalState {
  /** The switch answered by itself; the issuer never got the request. */
  REFUSED,
  /** The request may have reached the issuer. */
  FORWARDED,
  /** The issuer answered {@code 00}. */
  APPROVED,
  /** The issuer answered another code. */
  DECLINED,
  /** No usable answer. The acquirer was told {@code 68}, or nothing. */
  TIMED_OUT,
  /** It was approved, and the acquirer has reversed it. */
  REVERSING,
  /** The issuer has confirmed the reversal advice. */
  REVERSED;

  /** Whether a stored authorization may go from this state to {@code next}. */
  public boolean canBecome(JournalState next) {
    return switch (this) {
      case FORWARDED ->
          switch (next) {
            case REFUSED, APPROVED, DECLINED, TIMED_OUT -> true;
            case FORWARDED, REVERSING, REVERSED -> false;
          };
      case APPROVED -> next == REVERSING;
      case TIMED_OUT, REVERSING -> next == REVERSED;
      case REFUSED, DECLINED, REVERSED -> false;
    };
  }

  /** Whether a change to this state also writes to {@code saf}, and so has a method of its own. */
  boolean changesSaf() {
    return switch (this) {
      case TIMED_OUT, REVERSING, REVERSED -> true;
      case REFUSED, FORWARDED, APPROVED, DECLINED -> false;
    };
  }
}
