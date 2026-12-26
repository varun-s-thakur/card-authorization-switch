package cardswitch.server.journal;

import java.util.Locale;

/** Why an authorization has to be undone at its issuer (docs/design.md section 30). */
public enum ReversalReason {
  /** The issuer did not answer in time. */
  TIMEOUT,
  /** The link ended while the request waited. */
  LINK_LOST,
  /** The issuer answered, but its code does not say what became of the request. */
  UNUSABLE_ANSWER,
  /** The acquirer sent an {@code 0400}. */
  ACQUIRER_REVERSAL,
  /** The row was left over: nobody worked on it any more. */
  RECOVERED;

  /** As in the {@code saf} table and in the history. */
  String stored() {
    return name().toLowerCase(Locale.ROOT);
  }
}
