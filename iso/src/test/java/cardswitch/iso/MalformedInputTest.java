package cardswitch.iso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.Map;
import java.util.SortedMap;
import org.junit.jupiter.api.Test;

/**
 * One case per structural fault and per violation kind, with the exact kind,
 * field and place.
 */
class MalformedInputTest {

  // In an echo request: MTI 0-4, bitmaps 4-12 and 12-20, field 7 at 20, field 11
  // at 30, field 70 at
  // 36, 39 bytes in all.
  private static byte[] echo() {
    return IsoCodec.encode(SampleMessages.of(Mti.NETWORK_REQUEST));
  }

  private static byte[] changed(byte[] body, int at, int value) {
    byte[] copy = body.clone();
    copy[at] = (byte) value;
    return copy;
  }

  private static void assertUnreadable(
      byte[] body, StructuralFault fault, int field, int offset, int length) {
    assertThat(IsoCodec.decode(body))
        .isEqualTo(new DecodeResult.Unreadable(fault, field, offset, length));
  }

  private static DecodeResult.Invalid invalid(byte[] body) {
    DecodeResult result = IsoCodec.decode(body);
    assertThat(result).isInstanceOf(DecodeResult.Invalid.class);
    return (DecodeResult.Invalid) result;
  }

  @Test
  void bodyTooShort() {
    assertUnreadable(new byte[0], StructuralFault.BODY_TOO_SHORT, 0, 0, 0);
    assertUnreadable(Arrays.copyOf(echo(), 11), StructuralFault.BODY_TOO_SHORT, 0, 0, 11);
  }

  @Test
  void mtiNotNumeric() {
    assertUnreadable(changed(echo(), 0, 'A'), StructuralFault.MTI_NOT_NUMERIC, 0, 0, 4);
    assertUnreadable(changed(echo(), 3, 0xB0), StructuralFault.MTI_NOT_NUMERIC, 0, 0, 4);
  }

  @Test
  void mtiNotSupported() {
    assertUnreadable(Wire.message("0200", Map.of()), StructuralFault.MTI_NOT_SUPPORTED, 0, 0, 4);
  }

  @Test
  void secondaryBitmapMissing() {
    byte[] body = changed(Wire.message("0800", Map.of()), 4, 0x80);

    assertUnreadable(body, StructuralFault.SECONDARY_BITMAP_MISSING, 0, 12, 0);
    assertUnreadable(Arrays.copyOf(body, 19), StructuralFault.SECONDARY_BITMAP_MISSING, 0, 12, 7);
  }

  @Test
  void secondaryBitmapEmpty() {
    byte[] body = changed(Arrays.copyOf(Wire.message("0800", Map.of()), 20), 4, 0x80);

    assertUnreadable(body, StructuralFault.SECONDARY_BITMAP_EMPTY, 0, 12, 8);
  }

  @Test
  void tertiaryBitmap() {
    // Bit 65 is the first bit of the secondary bitmap; bit 70 stays set next to it.
    assertUnreadable(changed(echo(), 12, 0x84), StructuralFault.TERTIARY_BITMAP, 65, 12, 8);
  }

  @Test
  void fieldNotSupported_inEitherBitmap() {
    // Bit 5 beside bit 1 and 7, then bit 66 beside bit 70.
    assertUnreadable(changed(echo(), 4, 0x8A), StructuralFault.FIELD_NOT_SUPPORTED, 5, 4, 8);
    assertUnreadable(changed(echo(), 12, 0x44), StructuralFault.FIELD_NOT_SUPPORTED, 66, 12, 8);
  }

  @Test
  void anUnknownBit_isFoundBeforeAnyFieldIsRead() {
    byte[] cutShort = Arrays.copyOf(changed(echo(), 4, 0x8A), 22);

    assertUnreadable(cutShort, StructuralFault.FIELD_NOT_SUPPORTED, 5, 4, 8);
  }

  @Test
  void badLengthPrefix() {
    // An authorization request has no secondary bitmap, so field 2 starts at 12.
    byte[] body = IsoCodec.encode(SampleMessages.of(Mti.AUTHORIZATION_REQUEST));

    assertUnreadable(changed(body, 12, 'x'), StructuralFault.BAD_LENGTH_PREFIX, 2, 12, 0);
    assertUnreadable(changed(body, 13, ' '), StructuralFault.BAD_LENGTH_PREFIX, 2, 12, 0);
    assertUnreadable(changed(body, 12, '2'), StructuralFault.BAD_LENGTH_PREFIX, 2, 12, 26);
    assertUnreadable(
        Wire.message("0100", Map.of(32, "9".repeat(12))),
        StructuralFault.BAD_LENGTH_PREFIX,
        32,
        12,
        12);
  }

  @Test
  void fieldOverrunsMessage_whenAFixedFieldIsCutShort() {
    assertUnreadable(Arrays.copyOf(echo(), 38), StructuralFault.FIELD_OVERRUNS_MESSAGE, 70, 36, 3);
  }

  @Test
  void fieldOverrunsMessage_whenALengthPrefixOrItsValueIsCutShort() {
    byte[] body = Wire.message("0100", Map.of(32, "123456"));

    assertUnreadable(Arrays.copyOf(body, 13), StructuralFault.FIELD_OVERRUNS_MESSAGE, 32, 12, 2);
    assertUnreadable(Arrays.copyOf(body, 19), StructuralFault.FIELD_OVERRUNS_MESSAGE, 32, 12, 6);
  }

  @Test
  void trailingBytes() {
    assertUnreadable(Arrays.copyOf(echo(), 41), StructuralFault.TRAILING_BYTES, 0, 39, 2);
  }

  @Test
  void badFormat_isReportedOnce_notAlsoAsMissing() {
    DecodeResult.Invalid result = invalid(changed(echo(), 20, '9'));

    assertThat(result.violations())
        .containsExactly(
            new Violation(Violation.Kind.BAD_FORMAT, Field.TRANSMISSION_DATE_TIME, 20, 10));
    assertThat(result.mti()).isEqualTo(Mti.NETWORK_REQUEST);
    assertThat(result.validFields().fields())
        .containsExactly(Field.STAN, Field.NETWORK_MANAGEMENT_CODE);
  }

  @Test
  void badFormat_forAByteAbove0x7F() {
    SortedMap<Integer, String> fields = Wire.fields(SampleMessages.of(Mti.AUTHORIZATION_REQUEST));
    fields.put(42, "SAMPLE MERCHAN" + (char) 0xC9);

    assertThat(invalid(Wire.message("0100", fields)).violations())
        .extracting(Violation::kind, Violation::field)
        .containsExactly(
            org.assertj.core.api.Assertions.tuple(Violation.Kind.BAD_FORMAT, Field.MERCHANT_ID));
  }

  // Through decode() the content rules also refuse the replacement character Java
  // would put there,
  // so the check on the bytes is tested on its own.
  @Test
  void aByteAbove0x7F_isNeverTurnedIntoText() {
    byte[] slice = { 'A', (byte) 0xC9, 'B' };

    assertThat(IsoCodec.ascii(slice, 0, 3)).isEmpty();
    assertThat(IsoCodec.ascii(slice, 2, 1)).contains("B");
  }

  @Test
  void badFormat_forALengthTooShortForTheField() {
    for (String number : new String[] { "", "99999" }) {
      SortedMap<Integer, String> fields = Wire.fields(SampleMessages.of(Mti.AUTHORIZATION_REQUEST));
      fields.put(2, number);

      assertThat(invalid(Wire.message("0100", fields)).violations())
          .containsExactly(
              new Violation(Violation.Kind.BAD_FORMAT, Field.PAN, 12, number.length()));
    }
  }

  @Test
  void missing() {
    SortedMap<Integer, String> fields = Wire.fields(SampleMessages.of(Mti.NETWORK_REQUEST));
    fields.remove(70);

    assertThat(invalid(Wire.message("0800", fields)).violations())
        .containsExactly(
            new Violation(
                Violation.Kind.MISSING, Field.NETWORK_MANAGEMENT_CODE, Violation.NOT_ON_WIRE, 0));
  }

  @Test
  void notAllowed_saysWhereTheFieldIs_andKeepsItAmongTheValidOnes() {
    SortedMap<Integer, String> fields = Wire.fields(SampleMessages.of(Mti.NETWORK_REQUEST));
    fields.put(39, "00");

    DecodeResult.Invalid result = invalid(Wire.message("0800", fields));

    assertThat(result.violations())
        .containsExactly(new Violation(Violation.Kind.NOT_ALLOWED, Field.RESPONSE_CODE, 36, 2));
    assertThat(result.validFields().has(Field.RESPONSE_CODE)).isTrue();
  }

  @Test
  void violationsComeInFieldOrder() {
    SortedMap<Integer, String> fields = Wire.fields(SampleMessages.of(Mti.NETWORK_REQUEST));
    fields.remove(7);
    fields.put(39, "00");
    fields.put(70, "x01");

    assertThat(invalid(Wire.message("0800", fields)).violations())
        .extracting(violation -> violation.field().number())
        .containsExactly(7, 39, 70);
  }

  @Test
  void onlyNull_makesTheDecoderThrow() {
    assertThatThrownBy(() -> IsoCodec.decode(null)).isInstanceOf(NullPointerException.class);
  }
}
