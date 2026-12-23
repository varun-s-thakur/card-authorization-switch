package cardswitch.iso;

/** Why a message can't be split into fields. */
public enum StructuralFault {
  /** Shorter than an MTI and one bitmap. */
  BODY_TOO_SHORT,
  MTI_NOT_NUMERIC,
  /** Four digits, but not a type of the subset. */
  MTI_NOT_SUPPORTED,
  SECONDARY_BITMAP_MISSING,
  SECONDARY_BITMAP_EMPTY,
  TERTIARY_BITMAP,
  /** A bitmap names a field outside the subset. */
  FIELD_NOT_SUPPORTED,
  /**
   * A variable field's length is not 2 digits, or is above the field's maximum.
   */
  BAD_LENGTH_PREFIX,
  FIELD_OVERRUNS_MESSAGE,
  /** Bytes are left over after the last field. */
  TRAILING_BYTES
}
