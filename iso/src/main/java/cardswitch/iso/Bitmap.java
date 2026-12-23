package cardswitch.iso;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Bit numbers to bitmap bytes and back. Bit {@code n}, counted from 1, is in
 * byte {@code (n - 1) /
 * 8} with mask {@code 0x80 >> ((n - 1) % 8)}.
 */
final class Bitmap {

  static final int BYTES = 8;
  private static final int BITS = 64;

  /**
   * Set in the primary bitmap when a secondary bitmap follows. It is not a field.
   */
  static final int SECONDARY_FOLLOWS = 1;

  /** Would announce a third bitmap, which the subset does not have. */
  static final int TERTIARY_FOLLOWS = 65;

  private Bitmap() {
  }

  /**
   * The primary bitmap, followed by the secondary one if a bit above 64 is asked
   * for, in which case
   * bit 1 is set as well.
   */
  static byte[] write(Collection<Integer> bits) {
    boolean secondary = bits.stream().anyMatch(bit -> bit > BITS);
    byte[] bitmaps = new byte[secondary ? 2 * BYTES : BYTES];
    if (secondary) {
      set(bitmaps, SECONDARY_FOLLOWS);
    }
    for (int bit : bits) {
      set(bitmaps, bit);
    }
    return bitmaps;
  }

  /**
   * The bits set in the 8 bytes at {@code from}, in ascending order.
   *
   * @param firstBit the number of the first bit: 1 for the primary bitmap, 65 for
   *                 the secondary
   */
  static List<Integer> read(byte[] data, int from, int firstBit) {
    List<Integer> bits = new ArrayList<>();
    for (int i = 0; i < BITS; i++) {
      if ((data[from + i / 8] & mask(i)) != 0) {
        bits.add(firstBit + i);
      }
    }
    return bits;
  }

  private static void set(byte[] bitmaps, int bit) {
    bitmaps[(bit - 1) / 8] |= (byte) mask(bit - 1);
  }

  private static int mask(int zeroBasedBit) {
    return 0x80 >> (zeroBasedBit % 8);
  }
}
