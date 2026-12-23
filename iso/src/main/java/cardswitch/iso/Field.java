package cardswitch.iso;

import java.util.Arrays;
import java.util.Optional;

/**
 * The data fields of the subset, declared in ascending order, which is their
 * order on the wire.
 */
public enum Field {
  PAN(2, 12, 19, Layout.LLVAR, ContentRule.DIGITS),
  PROCESSING_CODE(3, 6, 6, Layout.ZERO_FILLED, ContentRule.DIGITS),
  AMOUNT(4, 12, 12, Layout.ZERO_FILLED, ContentRule.DIGITS),
  TRANSMISSION_DATE_TIME(7, 10, 10, Layout.ZERO_FILLED, ContentRule.DATE_TIME),
  STAN(11, 6, 6, Layout.ZERO_FILLED, ContentRule.TRACE_NUMBER),
  LOCAL_TIME(12, 6, 6, Layout.ZERO_FILLED, ContentRule.TIME),
  LOCAL_DATE(13, 4, 4, Layout.ZERO_FILLED, ContentRule.DATE),
  ACQUIRER_ID(32, 1, 11, Layout.LLVAR, ContentRule.DIGITS),
  RETRIEVAL_REFERENCE(37, 12, 12, Layout.SPACE_FILLED, ContentRule.PADDED_ALPHANUMERIC),
  AUTHORIZATION_CODE(38, 6, 6, Layout.SPACE_FILLED, ContentRule.PADDED_ALPHANUMERIC),
  RESPONSE_CODE(39, 2, 2, Layout.SPACE_FILLED, ContentRule.RESPONSE_CODE),
  TERMINAL_ID(41, 8, 8, Layout.SPACE_FILLED, ContentRule.PRINTABLE),
  MERCHANT_ID(42, 15, 15, Layout.SPACE_FILLED, ContentRule.PRINTABLE),
  CURRENCY(49, 3, 3, Layout.ZERO_FILLED, ContentRule.DIGITS),
  NETWORK_MANAGEMENT_CODE(70, 3, 3, Layout.ZERO_FILLED, ContentRule.DIGITS),
  ORIGINAL_DATA_ELEMENTS(90, 42, 42, Layout.ZERO_FILLED, ContentRule.ORIGINAL_DATA);

  private final int number;
  private final int minLength;
  private final int maxLength;
  private final Layout layout;
  private final ContentRule content;

  Field(int number, int minLength, int maxLength, Layout layout, ContentRule content) {
    this.number = number;
    this.minLength = minLength;
    this.maxLength = maxLength;
    this.layout = layout;
    this.content = content;
  }

  /** The field's number in the ISO 8583 bitmap. */
  public int number() {
    return number;
  }

  public static Optional<Field> fromNumber(int number) {
    return Arrays.stream(values()).filter(field -> field.number == number).findFirst();
  }

  Layout layout() {
    return layout;
  }

  int maxLength() {
    return maxLength;
  }

  /** Whether {@code wireValue}, padding included, follows this field's format. */
  boolean accepts(String wireValue) {
    return wireValue.length() >= minLength
        && wireValue.length() <= maxLength
        && content.accepts(wireValue);
  }

  /**
   * Fills a short value to the fixed width. A value that is too long comes back
   * as it is.
   */
  String pad(String value) {
    int missing = Math.max(0, maxLength - value.length());
    return switch (layout) {
      case ZERO_FILLED -> "0".repeat(missing) + value;
      case SPACE_FILLED -> value + " ".repeat(missing);
      case LLVAR -> value;
    };
  }
}
