package cardswitch.iso.card;

/** The Luhn check digit of a card number. */
public final class Luhn {

  private Luhn() {
  }

  /**
   * The digit that makes {@code digits} pass the Luhn check when it is appended.
   *
   * @throws IllegalArgumentException if {@code digits} is empty or holds anything
   *                                  but 0 to 9
   */
  public static int checkDigit(CharSequence digits) {
    if (!isDigits(digits)) {
      throw new IllegalArgumentException("digits required, got length " + digits.length());
    }
    int sum = 0;
    boolean doubled = true;
    for (int i = digits.length() - 1; i >= 0; i--) {
      int digit = digits.charAt(i) - '0';
      if (doubled) {
        digit *= 2;
        if (digit > 9) {
          digit -= 9;
        }
      }
      sum += digit;
      doubled = !doubled;
    }
    return (10 - sum % 10) % 10;
  }

  /**
   * Whether the last digit of {@code digits} is the check digit of the digits
   * before it.
   */
  public static boolean isValid(CharSequence digits) {
    int last = digits.length() - 1;
    return last > 0
        && isDigits(digits)
        && checkDigit(digits.subSequence(0, last)) == digits.charAt(last) - '0';
  }

  private static boolean isDigits(CharSequence text) {
    return !text.isEmpty() && text.chars().allMatch(c -> c >= '0' && c <= '9');
  }
}
