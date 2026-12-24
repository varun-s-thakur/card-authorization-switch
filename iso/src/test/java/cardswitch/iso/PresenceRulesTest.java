package cardswitch.iso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SortedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The table of docs/design.md section 13 and the error-reply rule, through both the encoder and the
 * decoder.
 */
class PresenceRulesTest {

  /**
   * The table as the design has it, typed again here. One letter per field, in the order of the
   * columns, which is the order of {@link Field}: M mandatory, E echo, 1 and 2 the conditions C1
   * and C2, a dot for not allowed.
   */
  private static String row(Mti mti) {
    return switch (mti) {
      case NETWORK_REQUEST -> "...MM.........M.";
      case NETWORK_RESPONSE -> "...EE.....M...E.";
      case AUTHORIZATION_REQUEST -> "MMMMMMMMM..MMM..";
      case AUTHORIZATION_RESPONSE -> ".EEEE..EE1ME.E..";
      case REVERSAL_REQUEST, REVERSAL_ADVICE, REVERSAL_ADVICE_REPEAT -> "MMMMMMMMM2.MMM.M";
      case REVERSAL_RESPONSE, REVERSAL_ADVICE_RESPONSE -> ".EEEE..EE.ME.E.E";
    };
  }

  private static char cell(Mti mti, Field field) {
    return row(mti).charAt(List.of(Field.values()).indexOf(field));
  }

  private static List<Field> echoFields(Mti mti) {
    return Arrays.stream(Field.values()).filter(field -> cell(mti, field) == 'E').toList();
  }

  /** A valid value for any field, taken from the sample messages. */
  private static String value(Field field) {
    return Arrays.stream(Mti.values())
        .map(mti -> Wire.fields(SampleMessages.of(mti)).get(field.number()))
        .filter(value -> value != null)
        .findFirst()
        .orElseThrow();
  }

  private static SortedMap<Integer, String> sample(Mti mti) {
    return Wire.fields(SampleMessages.of(mti));
  }

  private static List<String> decoderViolations(Mti mti, SortedMap<Integer, String> fields) {
    DecodeResult result = IsoCodec.decode(Wire.message(mti.code(), fields));
    return switch (result) {
      case DecodeResult.Valid valid -> List.of();
      case DecodeResult.Invalid invalid ->
          invalid.violations().stream()
              .map(v -> v.kind() + " field " + v.field().number())
              .toList();
      case DecodeResult.Unreadable unreadable -> throw new AssertionError(unreadable);
    };
  }

  private static List<String> encoderViolations(Mti mti, SortedMap<Integer, String> fields) {
    IsoMessage.Builder message = IsoMessage.builder(mti);
    fields.forEach((number, value) -> message.set(Field.fromNumber(number).orElseThrow(), value));
    String prefix = "message breaks the presence rules for " + mti.code() + ": ";
    try {
      byte[] bytes = IsoCodec.encode(message.build());
      assertThat(Arrays.equals(bytes, Wire.message(mti.code(), fields))).isTrue();
      return List.of();
    } catch (IllegalArgumentException e) {
      assertThat(e.getMessage()).startsWith(prefix);
      return List.of(e.getMessage().substring(prefix.length()).split(", ", -1));
    }
  }

  /** What both directions say about these fields. They must say the same. */
  private static List<String> violations(Mti mti, SortedMap<Integer, String> fields) {
    List<String> decoded = decoderViolations(mti, fields);
    assertThat(encoderViolations(mti, fields))
        .as("encoder and decoder agree on %s", mti.code())
        .isEqualTo(decoded);
    return decoded;
  }

  @ParameterizedTest
  @EnumSource(Mti.class)
  void echoedFields_areTheCellsMarkedE(Mti mti) {
    assertThat(mti.echoedFields()).containsExactlyElementsOf(echoFields(mti));
    assertThat(mti.echoedFields()).doesNotContain(Field.PAN);
  }

  @ParameterizedTest
  @EnumSource(Mti.class)
  void everyCellOfTheTable(Mti mti) {
    assertThat(violations(mti, sample(mti))).as("sample of %s", mti.code()).isEmpty();

    for (Field field : Field.values()) {
      SortedMap<Integer, String> without = sample(mti);
      without.remove(field.number());
      SortedMap<Integer, String> with = sample(mti);
      with.put(field.number(), value(field));
      String description = mti.code() + " field " + field.number();

      switch (cell(mti, field)) {
        // The samples approve, so the authorization code of C1 is mandatory in them.
        case 'M', 'E', '1' -> {
          List<String> expected = new ArrayList<>(List.of("MISSING field " + field.number()));
          // Without a response code there is no approval, so the code of C1 is not
          // allowed.
          if (mti == Mti.AUTHORIZATION_RESPONSE && field == Field.RESPONSE_CODE) {
            expected.add(0, "NOT_ALLOWED field 38");
          }
          assertThat(violations(mti, without)).as(description).isEqualTo(expected);
        }
        case '2' -> {
          assertThat(violations(mti, without)).as("%s left out", description).isEmpty();
          assertThat(violations(mti, with)).as("%s present", description).isEmpty();
        }
        case '.' ->
            assertThat(violations(mti, with))
                .as(description)
                .containsExactly("NOT_ALLOWED field " + field.number());
        default -> throw new AssertionError("unknown letter in " + row(mti));
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"05", "12", "30", "91"})
  void authorizationCode_isNotAllowedUnlessApproved(String code) {
    SortedMap<Integer, String> fields = sample(Mti.AUTHORIZATION_RESPONSE);
    fields.put(39, code);

    assertThat(violations(Mti.AUTHORIZATION_RESPONSE, fields))
        .containsExactly("NOT_ALLOWED field 38");

    fields.remove(38);
    assertThat(violations(Mti.AUTHORIZATION_RESPONSE, fields)).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({
    "NETWORK_RESPONSE, 30",
    "NETWORK_RESPONSE, 12",
    "AUTHORIZATION_RESPONSE, 30",
    "AUTHORIZATION_RESPONSE, 12",
    "REVERSAL_RESPONSE, 30",
    "REVERSAL_RESPONSE, 12",
    "REVERSAL_ADVICE_RESPONSE, 30",
    "REVERSAL_ADVICE_RESPONSE, 12"
  })
  void errorReply_mayLeaveOutAnyEchoField_butNothingElseIsRelaxed(Mti mti, String code) {
    SortedMap<Integer, String> reply = sample(mti);
    reply.remove(38);
    reply.put(39, code);
    assertThat(violations(mti, reply)).isEmpty();

    for (Field field : echoFields(mti)) {
      SortedMap<Integer, String> without = new java.util.TreeMap<>(reply);
      without.remove(field.number());
      assertThat(violations(mti, without)).as("without field %d", field.number()).isEmpty();
    }

    SortedMap<Integer, String> bare = new java.util.TreeMap<>();
    bare.put(39, code);
    assertThat(violations(mti, bare)).as("response code alone").isEmpty();

    for (Field field : Field.values()) {
      if (cell(mti, field) == '.' || cell(mti, field) == '1') {
        SortedMap<Integer, String> with = new java.util.TreeMap<>(reply);
        with.put(field.number(), value(field));
        assertThat(violations(mti, with))
            .as("with field %d", field.number())
            .containsExactly("NOT_ALLOWED field " + field.number());
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"30", "12"})
  void errorReply_stillRejectsAMalformedEchoField(String code) {
    for (Mti mti : Mti.values()) {
      for (Field field : echoFields(mti)) {
        SortedMap<Integer, String> reply = sample(mti);
        reply.remove(38);
        reply.put(39, code);
        // Tabs break every echo field's format and keep the field's width.
        String bad = "\t".repeat(reply.get(field.number()).length());
        reply.put(field.number(), bad);

        assertThat(decoderViolations(mti, reply))
            .as("%s field %d", mti.code(), field.number())
            .containsExactly("BAD_FORMAT field " + field.number());
        // The encoder never sees such a value: it can't be put into a message.
        assertThatThrownBy(() -> IsoMessage.builder(mti).set(field, bad))
            .isInstanceOf(IllegalArgumentException.class);
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"00", "05", "14", "51", "61", "68", "91", "94", "96"})
  void anyOtherCode_needsEveryEchoField(String code) {
    for (Mti mti : Mti.values()) {
      for (Field field : echoFields(mti)) {
        SortedMap<Integer, String> reply = sample(mti);
        if (!code.equals("00")) {
          reply.remove(38);
        }
        reply.put(39, code);
        reply.remove(field.number());

        assertThat(violations(mti, reply))
            .as("%s without field %d", mti.code(), field.number())
            .containsExactly("MISSING field " + field.number());
      }
    }
  }

  @Test
  void missingResponseCode_needsEveryEchoField() {
    SortedMap<Integer, String> reply = sample(Mti.NETWORK_RESPONSE);
    reply.remove(39);
    reply.remove(7);

    assertThat(violations(Mti.NETWORK_RESPONSE, reply))
        .containsExactly("MISSING field 7", "MISSING field 39");
  }

  @Test
  void malformedResponseCode_needsEveryEchoField() {
    SortedMap<Integer, String> reply = sample(Mti.NETWORK_RESPONSE);
    reply.put(39, "ZZ");
    reply.remove(7);

    assertThat(decoderViolations(Mti.NETWORK_RESPONSE, reply))
        .containsExactly("MISSING field 7", "BAD_FORMAT field 39");
    assertThatThrownBy(
            () -> IsoMessage.builder(Mti.NETWORK_RESPONSE).set(Field.RESPONSE_CODE, "ZZ"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
