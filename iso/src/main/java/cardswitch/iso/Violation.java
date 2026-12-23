package cardswitch.iso;

/**
 * A field that breaks a rule. It says which field and where, never what the
 * value was.
 *
 * @param offset where the field starts in the message, its length prefix
 *               included; {@link
 *               #NOT_ON_WIRE} for a missing field and for a message that has
 *               not been encoded
 * @param length the length of the value in bytes; 0 where there is no offset
 */
public record Violation(Kind kind, Field field, int offset, int length) {

  public static final int NOT_ON_WIRE = -1;

  public enum Kind {
    BAD_FORMAT,
    MISSING,
    NOT_ALLOWED
  }
}
