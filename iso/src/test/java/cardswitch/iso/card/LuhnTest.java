package cardswitch.iso.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LuhnTest {

  // The worked example of the algorithm. It is too short to be a card number.
  @Test
  void checkDigit_matchesTheWorkedExample() {
    assertThat(Luhn.checkDigit("7992739871")).isEqualTo(3);
    assertThat(Luhn.isValid("79927398713")).isTrue();
  }

  @Test
  void isValid_rejectsAnyOtherCheckDigit() {
    for (char digit = '0'; digit <= '9'; digit++) {
      assertThat(Luhn.isValid("7992739871" + digit))
          .as("check digit %s", digit)
          .isEqualTo(digit == '3');
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "", "0", "12a4", "1 34" })
  void isValid_isFalseForTextThatIsNotAtLeastTwoDigits(String text) {
    assertThat(Luhn.isValid(text)).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = { "", "12a4", "١٢" })
  void checkDigit_refusesAnythingButDigits(String text) {
    assertThatThrownBy(() -> Luhn.checkDigit(text))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("digits required, got length " + text.length());
  }
}
