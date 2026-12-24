package cardswitch.iso.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cardswitch.iso.Pan;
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
  @ValueSource(strings = {"401234", "989999", "199999", "99999", "999999999", "99999a", ""})
  void generate_refusesABinThatIsNotSixToEightDigitsStartingWith99(String bin) {
    assertThatThrownBy(() -> TestCards.generate(bin, 16, new SplittableRandom(SEED)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "a test card BIN is 6 to 8 digits starting with 99, got length " + bin.length());
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 0, 11, 20})
  void generate_refusesALengthOutside12To19(int length) {
    assertThatThrownBy(() -> TestCards.generate("999999", length, new SplittableRandom(SEED)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("a card number is 12 to 19 digits, got " + length);
  }

  // As above, no assertion prints a card: they compare booleans and counts.
  @Test
  void deck_isTheSameForTheSameArguments() {
    assertThat(TestCards.deck("99000101", 50, 7).equals(TestCards.deck("99000101", 50, 7)))
        .isTrue();
  }

  @Test
  void deck_isDifferentForAnotherSeedOrBin() {
    var deck = TestCards.deck("99000101", 50, 7);

    assertThat(deck.equals(TestCards.deck("99000101", 50, 8))).as("other seed").isFalse();
    assertThat(deck.equals(TestCards.deck("99000201", 50, 7))).as("other BIN").isFalse();
  }

  @Test
  void deck_holdsNoCardTwice_andEveryCardIsA16DigitTestCard() {
    var deck = TestCards.deck("99000101", 10_000, 7);

    assertThat(deck.stream().distinct().count()).isEqualTo(10_000);
    assertThat(
            deck.stream()
                .map(Pan::digits)
                .allMatch(n -> n.length() == 16 && n.startsWith("99000101") && Luhn.isValid(n)))
        .isTrue();
  }

  @Test
  void deck_refusesABinOutside99() {
    assertThatThrownBy(() -> TestCards.deck("40000001", 1, 7))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("a test card BIN");
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 0, 10_000_001, Integer.MAX_VALUE})
  void deck_refusesACountTheBinCannotHold(int count) {
    assertThatThrownBy(() -> TestCards.deck("99000101", count, 7))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("a deck of this BIN holds 1 to 10000000 cards, got " + count);
  }
}
