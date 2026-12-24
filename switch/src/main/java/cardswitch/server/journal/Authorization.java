package cardswitch.server.journal;

import cardswitch.server.card.ProtectedPan;

/**
 * What the journal keeps of a received {@code 0100}. The texts are as sent, padding included.
 *
 * @param key identifies the request
 * @param pan the card, protected with {@link IdempotencyKey#panContext()}
 * @param processingCode field 3
 * @param amount field 4, in minor units
 * @param currency field 49
 * @param localTime field 12
 * @param localDate field 13
 * @param rrn field 37
 * @param terminalId field 41
 * @param merchantId field 42
 */
public record Authorization(
    IdempotencyKey key,
    ProtectedPan pan,
    String processingCode,
    long amount,
    String currency,
    String localTime,
    String localDate,
    String rrn,
    String terminalId,
    String merchantId) {

  /** Without the free-text fields: a sender can put a card number there. */
  @Override
  public String toString() {
    return "Authorization[" + key + ", " + pan + "]";
  }
}
