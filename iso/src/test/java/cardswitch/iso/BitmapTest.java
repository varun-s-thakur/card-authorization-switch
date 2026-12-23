package cardswitch.iso;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BitmapTest {

  @ParameterizedTest
  @CsvSource({
      "1, 0, 128",
      "2, 0, 64",
      "8, 0, 1",
      "9, 1, 128",
      "64, 7, 1",
      "65, 8, 128",
      "70, 8, 4",
      "90, 11, 64",
      "128, 15, 1"
  })
  void write_putsABitInItsByte_andReadGivesItBack(int bit, int byteIndex, int mask) {
    byte[] bitmaps = Bitmap.write(List.of(bit));

    byte[] expected = new byte[bit > 64 ? 16 : 8];
    expected[byteIndex] = (byte) mask;
    if (bit > 64) {
      expected[0] = (byte) 0x80;
    }
    assertThat(bitmaps).isEqualTo(expected);

    int firstBit = bit > 64 ? 65 : 1;
    assertThat(Bitmap.read(bitmaps, bit > 64 ? 8 : 0, firstBit)).containsExactly(bit);
  }

  @Test
  void read_givesEveryBitInAscendingOrder() {
    byte[] bitmaps = Bitmap.write(List.of(70, 7, 90, 11));

    assertThat(Bitmap.read(bitmaps, 0, 1)).containsExactly(1, 7, 11);
    assertThat(Bitmap.read(bitmaps, 8, 65)).containsExactly(70, 90);
  }
}
