package cardswitch.iso;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The fixed lists of docs/design.md sections 10 and 12. */
class CodesTest {

  @ParameterizedTest
  @CsvSource({
      "0800, 0810",
      "0100, 0110",
      "0400, 0410",
      "0420, 0430",
      "0421, 0430",
      "0810,",
      "0110,",
      "0410,",
      "0430,"
  })
  void eachType_knowsWhatAnswersIt(String request, String response) {
    Mti mti = Mti.fromCode(request).orElseThrow();

    assertThat(mti.response().map(Mti::code).orElse(null)).isEqualTo(response);
  }

  @Test
  void theSubsetHasNineTypes_elevenCodes_andSixteenFieldsInAscendingOrder() {
    assertThat(Mti.values()).hasSize(9);
    assertThat(Arrays.stream(ResponseCode.values()).map(ResponseCode::code))
        .containsExactly("00", "05", "12", "14", "30", "51", "61", "68", "91", "94", "96");
    assertThat(Arrays.stream(Field.values()).map(Field::number))
        .containsExactly(2, 3, 4, 7, 11, 12, 13, 32, 37, 38, 39, 41, 42, 49, 70, 90);
  }

  @Test
  void unknownCodes_areNotFound() {
    assertThat(Mti.fromCode("0200")).isEmpty();
    assertThat(ResponseCode.fromCode("99")).isEmpty();
    assertThat(Field.fromNumber(1)).isEmpty();
  }
}
