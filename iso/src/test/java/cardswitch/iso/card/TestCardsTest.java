package cardswitch.iso.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.SplittableRandom;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TestCardsTest {

  private static final long SEED = 17;

  // No assertion here prints a number: they compare parts and report the
  // iteration.
  @Test
  void generatedCards_haveTheBinAndLength_passLuhn_andFailItWhenAnyDigitChanges() {
    RandomGenerator random = new SplittableRandom(SEED);
    for (int i = 0; i < 1_000; i++) {
      String bin = "99" + "0".repeat(i % 3) + (1000 + random.nextInt(9000));
      int length = 12 + i % 8;
      String number = TestCards.generate(bin, length, random).digits();

      assertThat(number.length()).as("card %d: length", i).isEqualTo(length);
      assertThat(number.startsWith(bin)).as("card %d: starts with %s", i, bin).isTrue();
      assertThat(Luhn.isValid(number)).as("card %d: passes Luhn", i).isTrue();
      for (int position = 0; position < length; position++) {
        for (char digit = '0'; digit <= '9'; digit++) {
          if (digit != number.charAt(position)) {
            StringBuilder changed = new StringBuilder(number);
            changed.setCharAt(position, digit);
            assertThat(Luhn.isValid(changed))
                .as("card %d: digit %d changed to %s", i, position, digit)
                .isFalse();
          }
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "401234", "989999", "199999", "99999", "999999999", "99999a", "" })
  void generate_refusesABinThatIsNotSixToEightDigitsStartingWith99(String bin) {
    assertThatThrownBy(() -> TestCards.generate(bin, 16, new SplittableRandom(SEED)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "a test card BIN is 6 to 8 digits starting with 99, got length " + bin.length());
  }

  @ParameterizedTest
  @ValueSource(ints = { -1, 0, 11, 20 })
  void generate_refusesALengthOutside12To19(int length) {
    assertThatThrownBy(() -> TestCards.generate("999999", length, new SplittableRandom(SEED)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("a card number is 12 to 19 digits, got " + length);
  }
}
