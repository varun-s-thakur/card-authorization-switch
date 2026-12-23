package cardswitch.iso;

import java.util.List;

/**
 * What the decoder made of a message. Bad input is one of these results, not an
 * exception.
 */
public sealed interface DecodeResult {

  /** Every field follows its format and the right fields are present. */
  record Valid(IsoMessage message) implements DecodeResult {
  }

  /**
   * The message could be split into fields, but some are malformed, missing or
   * not allowed.
   *
   * @param validFields only the fields that passed their format rule
   * @param violations  in ascending field order, never empty
   */
  record Invalid(IsoMessage validFields, List<Violation> violations) implements DecodeResult {
    public Invalid {
      violations = List.copyOf(violations);
      if (violations.isEmpty()) {
        throw new IllegalArgumentException("an invalid message has at least one violation");
      }
    }

    public Mti mti() {
      return validFields.mti();
    }
  }

  /**
   * The message can't be split into fields.
   *
   * @param field  the number of the field or bit at fault, or 0 if the fault is
   *               not about one
   * @param offset where in the message the fault was found
   * @param length a byte count whose meaning depends on the fault: the length of
   *               the message, of
   *               the bitmap or MTI, of the field, or of what is left over. It is
   *               0 for a length prefix that
   *               is not digits
   */
  record Unreadable(StructuralFault fault, int field, int offset, int length)
      implements DecodeResult {
  }
}
