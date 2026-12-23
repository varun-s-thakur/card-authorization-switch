package cardswitch.iso;

/**
 * A card number. It prints itself masked; only {@link #digits()} gives the full
 * value.
 *
 * @param digits 12 to 19 digits. The Luhn check is not part of this rule.
 */
public record Pan(String digits) {

  public Pan {
    // The message carries the length only, never the value.
    if (!Field.PAN.accepts(digits)) {
      throw new IllegalArgumentException(
          "a card number is 12 to 19 digits, got length " + digits.length());
    }
  }

  /** The first 6 digits, one {@code *} for each hidden digit, and the last 4. */
  public String masked() {
    int length = digits.length();
    return digits.substring(0, 6) + "*".repeat(length - 10) + digits.substring(length - 4);
  }

  @Override
  public String toString() {
    return masked();
  }
}
