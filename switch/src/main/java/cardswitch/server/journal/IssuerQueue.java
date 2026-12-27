package cardswitch.server.journal;

import java.time.Instant;
import java.util.Optional;

/**
 * The reversal advices of one issuer that are not done (docs/design.md section 39).
 *
 * @param pending advices that are still to be sent and confirmed
 * @param deadLetters advices that the switch has given up and a person has to act on
 * @param oldestPending when the oldest pending advice was queued; a {@code requeue} leaves it
 */
public record IssuerQueue(long pending, long deadLetters, Optional<Instant> oldestPending) {

  /** Of an issuer with nothing open. */
  public static final IssuerQueue EMPTY = new IssuerQueue(0, 0, Optional.empty());
}
