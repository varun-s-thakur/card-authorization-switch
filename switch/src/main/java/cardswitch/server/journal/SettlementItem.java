package cardswitch.server.journal;

import java.time.Instant;

/**
 * One line of a settlement file: a sale, or the reversal of one (docs/design.md section 48). It
 * holds the masked card number only.
 *
 * @param amount in minor units
 */
public record SettlementItem(
    Kind kind,
    long journalId,
    String acquirerId,
    String stan,
    Instant transmittedAt,
    String issuerId,
    String panMasked,
    String processingCode,
    long amount,
    String currency,
    String authCode,
    String rrn,
    String merchantId,
    String terminalId) {

  /** Which way the money moves. */
  public enum Kind {
    SALE,
    REVERSAL
  }
}
