package cardswitch.issuer;

import cardswitch.iso.Field;
import cardswitch.iso.IsoMessage;

/**
 * What an issuer knows an authorization by: the three fields that a reversal repeats in its field
 * 90.
 *
 * @param stan field 11
 * @param transmitted field 7, as sent
 * @param acquirerId field 32, filled with zeros on the left to 11 digits
 */
public record RequestKey(String stan, String transmitted, String acquirerId) {

  private static final int ACQUIRER_ID_LENGTH = 11;

  // Field 90: 4 digits of type, 6 of field 11, 10 of field 7, 11 of field 32, 11 of field 33.
  private static final int STAN_AT = 4;
  private static final int TRANSMITTED_AT = 10;
  private static final int ACQUIRER_AT = 20;
  private static final int FORWARDER_AT = 31;

  public RequestKey {
    acquirerId = "0".repeat(Math.max(0, ACQUIRER_ID_LENGTH - acquirerId.length())) + acquirerId;
  }

  /** The key of a valid {@code 0100}. */
  static RequestKey of(IsoMessage request) {
    return new RequestKey(
        request.get(Field.STAN).orElseThrow(),
        request.get(Field.TRANSMISSION_DATE_TIME).orElseThrow(),
        request.get(Field.ACQUIRER_ID).orElseThrow());
  }

  /** The key of the request that a valid reversal undoes. */
  static RequestKey ofOriginal(IsoMessage reversal) {
    String original = reversal.get(Field.ORIGINAL_DATA_ELEMENTS).orElseThrow();
    return new RequestKey(
        original.substring(STAN_AT, TRANSMITTED_AT),
        original.substring(TRANSMITTED_AT, ACQUIRER_AT),
        original.substring(ACQUIRER_AT, FORWARDER_AT));
  }
}
