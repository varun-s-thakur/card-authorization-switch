package cardswitch.iso;

import cardswitch.iso.card.TestCards;
import java.util.SplittableRandom;

/**
 * One valid message per type, for the tests of every module. The values are the
 * same on every call.
 */
public final class SampleMessages {

  private static final long CARD_SEED = 99;
  private static final String TRANSMITTED = "1223093817";
  private static final String TRACE = "000001";
  private static final String ACQUIRER = "123456";

  private SampleMessages() {
  }

  /**
   * The card of every sample that carries one: 16 digits from the test-card
   * generator.
   */
  public static Pan card() {
    return TestCards.generate("999999", 16, new SplittableRandom(CARD_SEED));
  }

  /**
   * The sample of a type. Responses approve, so the authorization response has a
   * code.
   */
  public static IsoMessage of(Mti mti) {
    IsoMessage.Builder message = IsoMessage.builder(mti);
    switch (mti) {
      case NETWORK_REQUEST -> echoFields(message);
      case NETWORK_RESPONSE -> {
        echoFields(message);
        message.responseCode(ResponseCode.APPROVED);
      }
      case AUTHORIZATION_REQUEST -> requestFields(message);
      case AUTHORIZATION_RESPONSE -> {
        responseFields(message);
        message.set(Field.AUTHORIZATION_CODE, "A1B2C3");
      }
      case REVERSAL_REQUEST, REVERSAL_ADVICE, REVERSAL_ADVICE_REPEAT -> {
        requestFields(message);
        message.set(Field.AUTHORIZATION_CODE, "A1B2C3");
        message.set(Field.ORIGINAL_DATA_ELEMENTS, originalData());
      }
      case REVERSAL_RESPONSE, REVERSAL_ADVICE_RESPONSE -> {
        responseFields(message);
        message.set(Field.ORIGINAL_DATA_ELEMENTS, originalData());
      }
    }
    return message.build();
  }

  private static void echoFields(IsoMessage.Builder message) {
    message
        .set(Field.TRANSMISSION_DATE_TIME, TRANSMITTED)
        .set(Field.STAN, TRACE)
        .set(Field.NETWORK_MANAGEMENT_CODE, "301");
  }

  private static void requestFields(IsoMessage.Builder message) {
    commonFields(message);
    message
        .pan(card())
        .set(Field.LOCAL_TIME, "150817")
        .set(Field.LOCAL_DATE, "1223")
        .set(Field.MERCHANT_ID, "SAMPLE MERCHANT");
  }

  private static void responseFields(IsoMessage.Builder message) {
    commonFields(message);
    message.responseCode(ResponseCode.APPROVED);
  }

  private static void commonFields(IsoMessage.Builder message) {
    message
        .set(Field.PROCESSING_CODE, "000000")
        .amount(12_345)
        .set(Field.TRANSMISSION_DATE_TIME, TRANSMITTED)
        .set(Field.STAN, TRACE)
        .set(Field.ACQUIRER_ID, ACQUIRER)
        .set(Field.RETRIEVAL_REFERENCE, "REF000000001")
        .set(Field.TERMINAL_ID, "TERM0001")
        .set(Field.CURRENCY, "840");
  }

  private static String originalData() {
    return Mti.AUTHORIZATION_REQUEST.code()
        + TRACE
        + TRANSMITTED
        + "00000"
        + ACQUIRER
        + "0".repeat(11);
  }
}
