package cardswitch.iso;

import java.time.Month;

/**
 * What the characters of a field may be. A rule is applied to a value as it is
 * on the wire, after
 * its length has been checked.
 */
enum ContentRule {
  DIGITS,
  /** Digits, not all zeros. */
  TRACE_NUMBER,
  /** {@code MMDDhhmmss}. */
  DATE_TIME,
  /** {@code hhmmss}. */
  TIME,
  /** {@code MMDD}. 29 February is allowed, as there is no year. */
  DATE,
  /** Letters and digits, then space padding. Not all spaces. */
  PADDED_ALPHANUMERIC,
  /** Printable ASCII, {@code 0x20} to {@code 0x7E}. */
  PRINTABLE,
  RESPONSE_CODE,
  /**
   * Original MTI, STAN, field 7, acquirer ID and forwarding ID of the message
   * being reversed.
   */
  ORIGINAL_DATA;

  boolean accepts(String value) {
    return switch (this) {
      case DIGITS -> isDigits(value);
      case TRACE_NUMBER -> isDigits(value) && value.chars().anyMatch(c -> c != '0');
      case DATE_TIME -> isDateTime(value);
      case TIME -> isTime(value);
      case DATE -> isDate(value);
      case PADDED_ALPHANUMERIC -> isPaddedAlphanumeric(value);
      case PRINTABLE -> value.chars().allMatch(c -> c >= 0x20 && c <= 0x7E);
      case RESPONSE_CODE -> ResponseCode.fromCode(value).isPresent();
      case ORIGINAL_DATA -> isOriginalData(value);
    };
  }

  private static boolean isDigits(String value) {
    return !value.isEmpty() && value.chars().allMatch(c -> c >= '0' && c <= '9');
  }

  private static int twoDigits(String value, int from) {
    return (value.charAt(from) - '0') * 10 + value.charAt(from + 1) - '0';
  }

  private static boolean isDate(String value) {
    if (!isDigits(value)) {
      return false;
    }
    int month = twoDigits(value, 0);
    int day = twoDigits(value, 2);
    return month >= 1 && month <= 12 && day >= 1 && day <= Month.of(month).maxLength();
  }

  private static boolean isTime(String value) {
    return isDigits(value)
        && twoDigits(value, 0) <= 23
        && twoDigits(value, 2) <= 59
        && twoDigits(value, 4) <= 59;
  }

  private static boolean isDateTime(String value) {
    return isDate(value.substring(0, 4)) && isTime(value.substring(4));
  }

  private static boolean isPaddedAlphanumeric(String value) {
    int end = value.length();
    while (end > 0 && value.charAt(end - 1) == ' ') {
      end--;
    }
    return end > 0
        && value
            .substring(0, end)
            .chars()
            .allMatch(
                c -> (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'));
  }

  // Positions: MTI 0-4, STAN 4-10, field 7 10-20, acquirer ID 20-31, forwarding
  // ID 31-42.
  private static boolean isOriginalData(String value) {
    return value.startsWith(Mti.AUTHORIZATION_REQUEST.code())
        && TRACE_NUMBER.accepts(value.substring(4, 10))
        && isDateTime(value.substring(10, 20))
        && isDigits(value.substring(20, 31))
        && value.substring(31).equals("0".repeat(11));
  }
}
