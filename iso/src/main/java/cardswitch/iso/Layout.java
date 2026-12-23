package cardswitch.iso;

/** How a field sits on the wire. */
enum Layout {
  /** Fixed width, right-justified, filled with zeros on the left. */
  ZERO_FILLED,
  /** Fixed width, left-justified, filled with spaces on the right. */
  SPACE_FILLED,
  /** Two ASCII digits of length, then the value with no padding. */
  LLVAR
}
