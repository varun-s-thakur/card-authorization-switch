package cardswitch.server.journal;

import cardswitch.iso.ResponseCode;
import cardswitch.server.card.PanHash;
import java.util.Optional;

/**
 * What a copy of a request needs of the row of the first (docs/design.md section 33).
 *
 * @param code empty while the row is {@link JournalState#FORWARDED}
 * @param authCode field 38, if the issuer approved it
 * @param pan the card, only to compare with
 * @param amount in minor units
 */
public record StoredAuthorization(
    long id,
    JournalState state,
    Optional<ResponseCode> code,
    Optional<String> authCode,
    PanHash pan,
    long amount,
    String currency,
    String processingCode) {}
