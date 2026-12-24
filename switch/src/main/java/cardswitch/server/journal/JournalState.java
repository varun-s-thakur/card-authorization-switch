package cardswitch.server.journal;

/** The states of an authorization and the changes allowed (docs/design.md section 21). */
public enum JournalState {
  /** The switch answered by itself; the issuer never got the request. */
  REFUSED,
  /** The request may have reached the issuer. */
  FORWARDED,
  /** The issuer answered {@code 00}. */
  APPROVED,
  /** The issuer answered another code. */
  DECLINED;

  /** Whether a stored authorization may go from this state to {@code next}. */
  public boolean canBecome(JournalState next) {
    return switch (this) {
      case FORWARDED -> next != FORWARDED;
      case REFUSED, APPROVED, DECLINED -> false;
    };
  }
}
