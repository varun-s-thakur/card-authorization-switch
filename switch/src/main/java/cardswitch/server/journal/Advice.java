package cardswitch.server.journal;

import java.time.Instant;
import java.util.Optional;

/**
 * A reversal advice that was claimed for one attempt, with all that its message needs
 * (docs/design.md section 31).
 *
 * @param id its row in {@code saf}
 * @param journalId the row of the authorization that it undoes
 * @param journalState the state of that row when the advice was claimed
 * @param earlierAttempts how often it was claimed before
 * @param stan field 11 of the advice, the same in every attempt
 * @param transmittedAt field 7 of the advice, the same in every attempt
 * @param original the authorization as the acquirer sent it
 * @param originalStan field 11 of the switch's own {@code 0100}
 * @param originalTransmittedAt field 7 of the switch's own {@code 0100}
 * @param authCode field 38 of the issuer's answer, if there was one
 */
public record Advice(
    long id,
    long journalId,
    JournalState journalState,
    int earlierAttempts,
    String stan,
    Instant transmittedAt,
    Authorization original,
    String originalStan,
    Instant originalTransmittedAt,
    Optional<String> authCode) {}
