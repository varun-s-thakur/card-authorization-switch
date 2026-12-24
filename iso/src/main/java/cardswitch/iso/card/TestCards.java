package cardswitch.iso.card;

import cardswitch.iso.Pan;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.random.RandomGenerator;

/**
 * The only source of card numbers. Every number it makes starts with {@code 99}, a prefix no card
 * scheme issues, and passes the Luhn check.
 */
public final class TestCards {

  private static final int DECK_LENGTH = 16;

  private TestCards() {}

  /**
   * A card number of {@code length} digits: the BIN, random digits, then the Luhn check digit.
   *
   * @param bin 6 to 8 digits starting with {@code 99}
   * @param length total number of digits, 12 to 19
   * @throws IllegalArgumentException if the BIN or the length is outside those rules
   */
  public static Pan generate(String bin, int length, RandomGenerator random) {
    requireTestBin(bin);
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

  /**
   * {@code count} different 16-digit cards. The same arguments give the same cards in the same
   * order, in every program and on every run, because the algorithm of {@link Random} is part of
   * its documentation.
   *
   * @param bin 6 to 8 digits starting with {@code 99}
   * @param count at least 1, and at most the number of different cards the BIN has room for
   * @throws IllegalArgumentException if the BIN or the count is outside those rules
   */
  public static List<Pan> deck(String bin, int count, long seed) {
    requireTestBin(bin);
    // The digits between the BIN and the check digit are what can differ.
    long room = Math.round(Math.pow(10, DECK_LENGTH - 1 - bin.length()));
    if (count < 1 || count > room) {
      throw new IllegalArgumentException(
          "a deck of this BIN holds 1 to " + room + " cards, got " + count);
    }
    Random random = new Random(seed);
    Set<Pan> cards = new LinkedHashSet<>();
    while (cards.size() < count) {
      cards.add(generate(bin, DECK_LENGTH, random));
    }
    return List.copyOf(cards);
  }

  private static void requireTestBin(String bin) {
    if (bin.length() < 6
        || bin.length() > 8
        || !bin.startsWith("99")
        || !bin.chars().allMatch(c -> c >= '0' && c <= '9')) {
      // The text is not repeated: someone may have passed a whole card number.
      throw new IllegalArgumentException(
          "a test card BIN is 6 to 8 digits starting with 99, got length " + bin.length());
    }
  }
}
