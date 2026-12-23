package cardswitch.iso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cardswitch.iso.card.TestCards;
import java.util.EnumSet;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The format of each field, docs/design.md section 12, through the builder. */
class FieldFormatTest {

  private static final String STAN = "000001";
  private static final String TRANSMITTED = "1223093817";

  private static String card(int length) {
    return TestCards.generate("999999", length, new SplittableRandom(length)).digits();
  }

  private static String originalData(String mti, String stan, String sent, String forwarder) {
    return mti + stan + sent + "00000123456" + forwarder;
  }

  private static String originalData() {
    return originalData("0100", STAN, TRANSMITTED, "0".repeat(11));
  }

  /** Field, what is given to the builder, and what it stores. */
  static Stream<Arguments> accepted() {
    return Stream.of(
        Arguments.of(Field.PROCESSING_CODE, "1", "000001"),
        Arguments.of(Field.PROCESSING_CODE, "999999", "999999"),
        Arguments.of(Field.AMOUNT, "5", "000000000005"),
        Arguments.of(Field.AMOUNT, "9".repeat(12), "9".repeat(12)),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "0101000000", "0101000000"),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "101000000", "0101000000"),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "1231235959", "1231235959"),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "0229120000", "0229120000"),
        Arguments.of(Field.STAN, "1", STAN),
        Arguments.of(Field.STAN, "999999", "999999"),
        Arguments.of(Field.LOCAL_TIME, "000000", "000000"),
        Arguments.of(Field.LOCAL_TIME, "235959", "235959"),
        Arguments.of(Field.LOCAL_DATE, "101", "0101"),
        Arguments.of(Field.LOCAL_DATE, "0229", "0229"),
        Arguments.of(Field.LOCAL_DATE, "0430", "0430"),
        Arguments.of(Field.LOCAL_DATE, "1231", "1231"),
        Arguments.of(Field.ACQUIRER_ID, "7", "7"),
        Arguments.of(Field.ACQUIRER_ID, "9".repeat(11), "9".repeat(11)),
        Arguments.of(Field.RETRIEVAL_REFERENCE, "a", "a" + " ".repeat(11)),
        Arguments.of(Field.RETRIEVAL_REFERENCE, "AZaz09AZaz09", "AZaz09AZaz09"),
        Arguments.of(Field.AUTHORIZATION_CODE, "Z", "Z     "),
        Arguments.of(Field.AUTHORIZATION_CODE, "A1B2C3", "A1B2C3"),
        Arguments.of(Field.RESPONSE_CODE, "00", "00"),
        Arguments.of(Field.RESPONSE_CODE, "96", "96"),
        Arguments.of(Field.TERMINAL_ID, "T", "T       "),
        Arguments.of(Field.TERMINAL_ID, " ~!a 9-", " ~!a 9- "),
        Arguments.of(Field.MERCHANT_ID, "M", "M" + " ".repeat(14)),
        Arguments.of(Field.MERCHANT_ID, "A SHOP, NO. 15!", "A SHOP, NO. 15!"),
        Arguments.of(Field.CURRENCY, "8", "008"),
        Arguments.of(Field.CURRENCY, "999", "999"),
        Arguments.of(Field.NETWORK_MANAGEMENT_CODE, "1", "001"),
        Arguments.of(Field.NETWORK_MANAGEMENT_CODE, "999", "999"),
        Arguments.of(Field.ORIGINAL_DATA_ELEMENTS, originalData(), originalData()));
  }

  static Stream<Arguments> refused() {
    return Stream.of(
        Arguments.of(Field.PAN, "9".repeat(11)),
        Arguments.of(Field.PAN, "9".repeat(20)),
        Arguments.of(Field.PAN, "9".repeat(15) + "x"),
        Arguments.of(Field.PROCESSING_CODE, "9".repeat(7)),
        Arguments.of(Field.PROCESSING_CODE, "00000x"),
        Arguments.of(Field.AMOUNT, "9".repeat(13)),
        Arguments.of(Field.AMOUNT, "-1"),
        Arguments.of(Field.AMOUNT, "1.00"),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "12230938170"),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "0230120000"),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "0431120000"),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "1301120000"),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "0001120000"),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "0100120000"),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "1223240000"),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "1223006000"),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "1223000060"),
        Arguments.of(Field.TRANSMISSION_DATE_TIME, "122309381x"),
        Arguments.of(Field.STAN, "0"),
        Arguments.of(Field.STAN, "1000000"),
        Arguments.of(Field.STAN, "00000x"),
        Arguments.of(Field.LOCAL_TIME, "240000"),
        Arguments.of(Field.LOCAL_TIME, "1234567"),
        Arguments.of(Field.LOCAL_TIME, "12:345"),
        Arguments.of(Field.LOCAL_DATE, "0230"),
        Arguments.of(Field.LOCAL_DATE, "12230"),
        Arguments.of(Field.LOCAL_DATE, "12/3"),
        Arguments.of(Field.ACQUIRER_ID, "9".repeat(12)),
        Arguments.of(Field.ACQUIRER_ID, "12a"),
        Arguments.of(Field.RETRIEVAL_REFERENCE, "A".repeat(13)),
        Arguments.of(Field.RETRIEVAL_REFERENCE, " ".repeat(12)),
        Arguments.of(Field.RETRIEVAL_REFERENCE, "AB CD"),
        Arguments.of(Field.RETRIEVAL_REFERENCE, " AB"),
        Arguments.of(Field.RETRIEVAL_REFERENCE, "AB-1"),
        Arguments.of(Field.RETRIEVAL_REFERENCE, "ABé"),
        Arguments.of(Field.AUTHORIZATION_CODE, "A".repeat(7)),
        Arguments.of(Field.AUTHORIZATION_CODE, "A_"),
        Arguments.of(Field.RESPONSE_CODE, "000"),
        Arguments.of(Field.RESPONSE_CODE, "99"),
        Arguments.of(Field.RESPONSE_CODE, "0"),
        Arguments.of(Field.TERMINAL_ID, "T".repeat(9)),
        Arguments.of(Field.TERMINAL_ID, "TAB\t"),
        Arguments.of(Field.TERMINAL_ID, "DEL\u007f"),
        Arguments.of(Field.MERCHANT_ID, "M".repeat(16)),
        Arguments.of(Field.MERCHANT_ID, "Café"),
        Arguments.of(Field.CURRENCY, "1000"),
        Arguments.of(Field.CURRENCY, "USD"),
        Arguments.of(Field.NETWORK_MANAGEMENT_CODE, "3010"),
        Arguments.of(Field.NETWORK_MANAGEMENT_CODE, "3O1"),
        Arguments.of(Field.ORIGINAL_DATA_ELEMENTS, originalData() + "0"),
        Arguments.of(
            Field.ORIGINAL_DATA_ELEMENTS, originalData("0400", STAN, TRANSMITTED, "0".repeat(11))),
        Arguments.of(
            Field.ORIGINAL_DATA_ELEMENTS,
            originalData("0100", "000000", TRANSMITTED, "0".repeat(11))),
        Arguments.of(
            Field.ORIGINAL_DATA_ELEMENTS, originalData("0100", STAN, "0230093817", "0".repeat(11))),
        Arguments.of(
            Field.ORIGINAL_DATA_ELEMENTS,
            originalData("0100", STAN, TRANSMITTED, "0".repeat(10) + "1")),
        Arguments.of(
            Field.ORIGINAL_DATA_ELEMENTS,
            "0100" + STAN + TRANSMITTED + "0000012345x" + "0".repeat(11)));
  }

  // The values stay out of the test names: some are as long as card numbers.
  @ParameterizedTest(name = "{0} case {index}")
  @MethodSource("accepted")
  void builder_storesAValidValueAsOnTheWire(Field field, String given, String stored) {
    IsoMessage message = IsoMessage.builder(Mti.AUTHORIZATION_REQUEST).set(field, given).build();

    assertThat(message.get(field)).contains(stored);
  }

  @ParameterizedTest(name = "{0} case {index}")
  @MethodSource("refused")
  void builder_refusesAValueThatBreaksTheFormat(Field field, String given) {
    IsoMessage.Builder builder = IsoMessage.builder(Mti.AUTHORIZATION_REQUEST);

    assertThatThrownBy(() -> builder.set(field, given))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void cardNumber_isAcceptedFromTwelveToNineteenDigits() {
    for (int length : new int[] {12, 19}) {
      IsoMessage message =
          IsoMessage.builder(Mti.AUTHORIZATION_REQUEST).set(Field.PAN, card(length)).build();

      assertThat(message.pan().orElseThrow().digits().length()).isEqualTo(length);
    }
  }

  @Test
  void everyFieldHasAnAcceptedAndARefusedCase() {
    Set<Field> accepted = EnumSet.of(Field.PAN);
    accepted().forEach(a -> accepted.add((Field) a.get()[0]));
    Set<Field> refused = EnumSet.noneOf(Field.class);
    refused().forEach(a -> refused.add((Field) a.get()[0]));

    assertThat(accepted).containsExactlyInAnyOrder(Field.values());
    assertThat(refused).containsExactlyInAnyOrder(Field.values());
  }
}
