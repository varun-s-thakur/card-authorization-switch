package cardswitch.iso;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.SortedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class IsoCodecRoundTripTest {

  /**
   * The echo request of docs/design.md section 12, without its length prefix,
   * typed from there. A
   * round trip alone can't see an error that both directions share; these bytes
   * can.
   */
  private static final byte[] GOLDEN_ECHO = {
      // MTI 0800
      0x30,
      0x38,
      0x30,
      0x30,
      // primary bitmap: bits 1, 7, 11
      (byte) 0x82,
      0x20,
      0x00,
      0x00,
      0x00,
      0x00,
      0x00,
      0x00,
      // secondary bitmap: bit 70
      0x04,
      0x00,
      0x00,
      0x00,
      0x00,
      0x00,
      0x00,
      0x00,
      // field 7
      0x31,
      0x32,
      0x32,
      0x33,
      0x30,
      0x39,
      0x33,
      0x38,
      0x31,
      0x37,
      // field 11
      0x30,
      0x30,
      0x30,
      0x30,
      0x30,
      0x31,
      // field 70
      0x33,
      0x30,
      0x31
  };

  private static IsoMessage goldenEcho() {
    return IsoMessage.builder(Mti.NETWORK_REQUEST)
        .set(Field.TRANSMISSION_DATE_TIME, "1223093817")
        .set(Field.STAN, "000001")
        .set(Field.NETWORK_MANAGEMENT_CODE, "301")
        .build();
  }

  @Test
  void encode_givesTheGoldenFrame() {
    assertThat(IsoCodec.encode(goldenEcho())).hasSize(0x27).isEqualTo(GOLDEN_ECHO);
  }

  @Test
  void decode_readsTheGoldenFrame() {
    assertThat(IsoCodec.decode(GOLDEN_ECHO)).isEqualTo(new DecodeResult.Valid(goldenEcho()));
  }

  // Byte arrays are compared as booleans: a failure must not print the card
  // number's bytes.
  @ParameterizedTest
  @EnumSource(Mti.class)
  void everyType_decodesToAnEqualMessageWithTheSameBytes(Mti mti) {
    IsoMessage sample = SampleMessages.of(mti);
    SortedMap<Integer, String> fields = Wire.fields(sample);

    byte[] bytes = IsoCodec.encode(sample);
    DecodeResult decoded = IsoCodec.decode(bytes);

    assertThat(Arrays.equals(bytes, Wire.message(mti.code(), fields)))
        .as("bytes of %s as built by hand", mti.code())
        .isTrue();
    assertThat(decoded).isEqualTo(new DecodeResult.Valid(sample));
    assertThat(Arrays.equals(IsoCodec.encode(((DecodeResult.Valid) decoded).message()), bytes))
        .as("same bytes again for %s", mti.code())
        .isTrue();
  }
}
