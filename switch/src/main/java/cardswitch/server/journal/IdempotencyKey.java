package cardswitch.server.journal;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * What makes two copies of a request the same request.
 *
 * @param acquirerId field 32, kept in one form: filled with zeros on the left to 11 digits
 * @param stan field 11
 * @param transmittedAt field 7 with its year, from {@link TransmissionTime}
 */
public record IdempotencyKey(String acquirerId, String stan, Instant transmittedAt) {

  private static final int ACQUIRER_ID_LENGTH = 11;

  public IdempotencyKey {
    if (acquirerId.isEmpty() || acquirerId.length() > ACQUIRER_ID_LENGTH) {
      throw new IllegalArgumentException("an acquirer ID is 1 to 11 digits");
    }
    acquirerId = "0".repeat(ACQUIRER_ID_LENGTH - acquirerId.length()) + acquirerId;
    requireWholeSeconds(transmittedAt);
  }

  /** The text that binds an encrypted card number to its row. Changing it makes rows unreadable. */
  public String panContext() {
    return acquirerId + "|" + stan + "|" + transmittedAt;
  }

  /** Field 7 has no fractions, so an instant with one can't be what was on the wire. */
  static void requireWholeSeconds(Instant fieldSeven) {
    if (!fieldSeven.equals(fieldSeven.truncatedTo(ChronoUnit.SECONDS))) {
      throw new IllegalArgumentException("field 7 has whole seconds only");
    }
  }
}
