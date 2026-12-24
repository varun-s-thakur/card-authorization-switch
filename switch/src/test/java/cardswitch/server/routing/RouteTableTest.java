package cardswitch.server.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import cardswitch.iso.Pan;
import cardswitch.iso.card.TestCards;
import cardswitch.server.routing.RouteTable.Route;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RouteTableTest {

  private static final RouteTable TABLE =
      new RouteTable(
          List.of(
              new Route(99_000_300, 99_000_399, "BANK_B"),
              new Route(99_000_100, 99_000_199, "BANK_A"),
              new Route(99_000_200, 99_000_200, "BANK_B")));

  private static final long CARD_SEED = 26;

  private static Pan card(String firstEight, int length) {
    return TestCards.generate(firstEight, length, new SplittableRandom(CARD_SEED));
  }

  @ParameterizedTest
  @CsvSource({
    "99000100, BANK_A",
    "99000150, BANK_A",
    "99000199, BANK_A",
    "99000200, BANK_B",
    "99000300, BANK_B",
    "99000399, BANK_B"
  })
  void cardInARange_bothEndsIncluded_hasItsIssuer(String bin, String issuer) {
    assertThat(TABLE.issuerFor(card(bin, 16))).contains(issuer);
  }

  @ParameterizedTest
  @ValueSource(strings = {"99000099", "99000201", "99000299", "99000400", "99999999"})
  void cardOutsideEveryRange_hasNone(String bin) {
    assertThat(TABLE.issuerFor(card(bin, 16))).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(ints = {12, 13, 14, 15, 16, 17, 18, 19})
  void everyLengthOfCard_isRoutedByItsFirstEightDigits(int length) {
    assertThat(TABLE.issuerFor(card("99000199", length))).contains("BANK_A");
  }

  @Test
  void withoutRoutes_noCardHasAnIssuer() {
    assertThat(new RouteTable(List.of()).issuerFor(card("99000100", 16))).isEmpty();
  }

  @Test
  void overlappingRanges_areRefused() {
    Route range = new Route(99_000_100, 99_000_199, "BANK_A");

    assertThatIllegalArgumentException()
        .isThrownBy(
            () -> new RouteTable(List.of(range, new Route(99_000_199, 99_000_250, "BANK_B"))));
    assertThatIllegalArgumentException()
        .isThrownBy(
            () -> new RouteTable(List.of(range, new Route(99_000_100, 99_000_100, "BANK_B"))));
  }
}
