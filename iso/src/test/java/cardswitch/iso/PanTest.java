package cardswitch.iso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cardswitch.iso.card.TestCards;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PanTest {

  private static Pan card(int length) {
    return TestCards.generate("999999", length, new SplittableRandom(length));
  }

  @ParameterizedTest
  @ValueSource(ints = {12, 16, 19})
  void masked_keepsTheFirstSixAndLastFour(int length) {
    Pan pan = card(length);
    String digits = pan.digits();

    String expected =
        digits.substring(0, 6) + "*".repeat(length - 10) + digits.substring(length - 4);

    // Compared as booleans: if masking breaks, a failure must not print the number.
    assertThat(pan.masked().equals(expected)).as("masked()").isTrue();
    assertThat(pan.toString().equals(expected)).as("toString()").isTrue();
  }

  @ParameterizedTest
  @ValueSource(ints = {12, 16, 19})
  void printedForms_neverHoldTheFullNumber(int length) {
    Pan pan = card(length);
    IsoMessage message = IsoMessage.builder(Mti.AUTHORIZATION_REQUEST).pan(pan).build();
    Violation violation =
        new Violation(Violation.Kind.MISSING, Field.STAN, Violation.NOT_ON_WIRE, 0);
    DecodeResult invalid = new DecodeResult.Invalid(message, java.util.List.of(violation));

    for (String text :
        new String[] {
          pan.toString(),
          message.toString(),
          new DecodeResult.Valid(message).toString(),
          invalid.toString()
        }) {
      assertThat(text.contains(pan.digits())).as("full number printed").isFalse();
      assertThat(text.contains(pan.masked())).as("masked number printed").isTrue();
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {12, 15})
  void aCardNumberPutIntoTheMerchantId_isMaskedWhenPrinted(int length) {
    Pan pan = card(length);
    IsoMessage message =
        IsoMessage.builder(Mti.AUTHORIZATION_REQUEST).set(Field.MERCHANT_ID, pan.digits()).build();

    assertThat(message.toString().contains(pan.digits())).as("full number printed").isFalse();
    assertThat(message.toString().contains(pan.masked())).as("masked number printed").isTrue();
  }

  @Test
  void tenDigitsInTheMerchantId_arePrintedAsTheyAre() {
    IsoMessage message =
        IsoMessage.builder(Mti.AUTHORIZATION_REQUEST)
            .set(Field.MERCHANT_ID, "SHOP " + "1".repeat(10))
            .build();

    assertThat(message.toString()).contains("42=SHOP " + "1".repeat(10));
  }

  @Test
  void refusedNumbers_areReportedByLengthOnly() {
    String digits = card(19).digits();

    assertRefusedByLengthOnly(digits + "7");
    assertRefusedByLengthOnly(digits.substring(0, 15) + "x");
    assertRefusedByLengthOnly(digits.substring(0, 11));
  }

  /** Compares booleans, so that a failure can't print a message that holds the number. */
  private static void assertRefusedByLengthOnly(String digits) {
    String expected = "a card number is 12 to 19 digits, got length " + digits.length();
    assertThatThrownBy(() -> new Pan(digits))
        .isInstanceOfSatisfying(
            IllegalArgumentException.class,
            e ->
                assertThat(expected.equals(e.getMessage()))
                    .as("the message is the length only, for length " + digits.length())
                    .isTrue());
  }

  @Test
  void violationOnTheCardNumber_saysHowLongItWasAndNothingElse() {
    String digits = card(16).digits();
    String broken = digits.substring(0, 15) + "x";

    DecodeResult result = IsoCodec.decode(Wire.message("0100", java.util.Map.of(2, broken)));

    assertThat(result).isInstanceOf(DecodeResult.Invalid.class);
    assertThat(((DecodeResult.Invalid) result).violations())
        .contains(new Violation(Violation.Kind.BAD_FORMAT, Field.PAN, 12, 16));
    assertThat(result.toString().contains(digits.substring(0, 15))).isFalse();
  }

  @Test
  void get_doesNotGiveOutTheCardNumber() {
    IsoMessage message = SampleMessages.of(Mti.AUTHORIZATION_REQUEST);

    assertThatThrownBy(() -> message.get(Field.PAN))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("field 2 is read with pan()");
    assertThat(message.pan()).contains(SampleMessages.card());
  }
}
