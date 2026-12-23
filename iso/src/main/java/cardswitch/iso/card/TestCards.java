package cardswitch.iso.card;

import cardswitch.iso.Pan;
import java.util.random.RandomGenerator;

/**
 * The only source of card numbers. Every number it makes starts with
 * {@code 99}, a prefix no card
 * scheme issues, and passes the Luhn check.
 */
public final class TestCards {

  private TestCards() {
  }

  /**
   * A card number of {@code length} digits: the BIN, random digits, then the Luhn
   * check digit.
   *
   * @param bin    6 to 8 digits starting with {@code 99}
   * @param length total number of digits, 12 to 19
   * @throws IllegalArgumentException if the BIN or the length is outside those
   *                                  rules
   */
  public static Pan generate(String bin, int length, RandomGenerator random) {
    if (bin.length() < 6
        || bin.length() > 8
        || !bin.startsWith("99")
        || !bin.chars().allMatch(c -> c >= '0' && c <= '9')) {
      // The text is not repeated: someone may have passed a whole card number.
      throw new IllegalArgumentException(
          "a test card BIN is 6 to 8 digits starting with 99, got length " + bin.length());
    }
    if (length < 12 || length > 19) {
      throw new IllegalArgumentException("a card number is 12 to 19 digits, got " + length);
    }
    StringBuilder number = new StringBuilder(length).append(bin);
    while (number.length() < length - 1) {
      number.append(random.nextInt(10));
    }
    number.append(Luhn.checkDigit(number));
    return new Pan(number.toString());
  }
}
