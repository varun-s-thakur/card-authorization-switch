package cardswitch.iso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class IsoMessageBuilderTest {

  private final IsoMessage.Builder builder = IsoMessage.builder(Mti.AUTHORIZATION_REQUEST);

  @Test
  void aFieldSetTwice_isRefused() {
    builder.set(Field.STAN, "1").pan(SampleMessages.card());

    assertThatThrownBy(() -> builder.set(Field.STAN, "2"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("field 11 is already set");
    assertThatThrownBy(() -> builder.pan(SampleMessages.card()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("field 2 is already set");
  }

  @Test
  void aValueThatIsTooLong_isRefusedByFieldAndLength() {
    assertThatThrownBy(() -> builder.set(Field.STAN, "1234567"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("field 11: bad value of length 7");
  }

  @Test
  void anEmptyValue_isNotPaddedIntoAValidOne() {
    assertThatThrownBy(() -> builder.set(Field.AMOUNT, ""))
        .hasMessage("field 4: bad value of length 0");
    assertThatThrownBy(() -> builder.set(Field.TERMINAL_ID, ""))
        .hasMessage("field 41: bad value of length 0");
  }

  @Test
  void amount_isReadBackAsMinorUnits() {
    IsoMessage message = builder.amount(999_999_999_999L).build();

    assertThat(message.amount()).hasValue(999_999_999_999L);
    assertThat(IsoMessage.builder(Mti.NETWORK_REQUEST).build().amount()).isEmpty();
  }

  @Test
  void amountThatDoesNotFit_isRefused() {
    assertThatThrownBy(() -> builder.amount(-1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> builder.amount(1_000_000_000_000L))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aBuiltMessage_doesNotChangeWhenTheBuilderIsUsedAgain() {
    IsoMessage message = builder.set(Field.STAN, "1").build();

    builder.set(Field.CURRENCY, "840").pan(SampleMessages.card());

    assertThat(message.fields()).containsExactly(Field.STAN);
    assertThat(message.has(Field.CURRENCY)).isFalse();
    assertThat(message.pan()).isEmpty();
    assertThatThrownBy(() -> message.fields().clear())
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void fields_areListedInAscendingOrder() {
    IsoMessage message =
        builder.set(Field.CURRENCY, "840").set(Field.STAN, "1").pan(SampleMessages.card()).build();

    assertThat(message.fields()).containsExactly(Field.PAN, Field.STAN, Field.CURRENCY);
  }

  @Test
  void messagesAreEqual_whenTypeAndEveryFieldAre() {
    IsoMessage sample = SampleMessages.of(Mti.REVERSAL_ADVICE);

    assertThat(SampleMessages.of(Mti.REVERSAL_ADVICE)).isEqualTo(sample).hasSameHashCodeAs(sample);
    assertThat(SampleMessages.of(Mti.REVERSAL_ADVICE_REPEAT)).isNotEqualTo(sample);
    assertThat(builder.set(Field.STAN, "1").build())
        .isNotEqualTo(IsoMessage.builder(Mti.AUTHORIZATION_REQUEST).set(Field.STAN, "2").build())
        .isNotEqualTo(
            IsoMessage.builder(Mti.AUTHORIZATION_REQUEST)
                .set(Field.STAN, "1")
                .pan(SampleMessages.card())
                .build());
  }
}
