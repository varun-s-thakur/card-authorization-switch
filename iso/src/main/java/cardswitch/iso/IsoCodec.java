package cardswitch.iso;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Turns a message into its bytes and back: MTI, bitmaps, then the fields in
 * ascending order. The
 * 2-byte length prefix of a frame is not part of it.
 */
public final class IsoCodec {

  private static final int MTI_LENGTH = 4;
  private static final int PREFIX_LENGTH = 2;

  private IsoCodec() {
  }

  /**
   * The bytes of a message.
   *
   * @throws IllegalArgumentException if a field is missing or not allowed for the
   *                                  message type.
   *                                  Sending such a message would be a bug in
   *                                  this program.
   */
  public static byte[] encode(IsoMessage message) {
    List<Violation> violations = PresenceRules.check(message, Set.of());
    if (!violations.isEmpty()) {
      throw new IllegalArgumentException(
          "message breaks the presence rules for "
              + message.mti().code()
              + ": "
              + violations.stream()
                  .map(v -> v.kind() + " field " + v.field().number())
                  .collect(Collectors.joining(", ")));
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    write(out, message.mti().code());
    out.writeBytes(Bitmap.write(message.fields().stream().map(Field::number).toList()));
    for (Field field : message.fields()) {
      String value = message.wireValue(field);
      if (field.layout() == Layout.LLVAR) {
        write(out, (value.length() < 10 ? "0" : "") + value.length());
      }
      write(out, value);
    }
    return out.toByteArray();
  }

  /**
   * Reads a message. It returns a result for any input and throws only if
   * {@code body} is null. The
   * checks are made in three steps: split into fields, check each field's format,
   * check which
   * fields are present. A failure of the first gives
   * {@link DecodeResult.Unreadable}; the other two
   * are reported together.
   */
  public static DecodeResult decode(byte[] body) {
    Objects.requireNonNull(body, "body");
    if (body.length < MTI_LENGTH + Bitmap.BYTES) {
      return unreadable(StructuralFault.BODY_TOO_SHORT, 0, 0, body.length);
    }
    for (int i = 0; i < MTI_LENGTH; i++) {
      if (!isDigit(body[i])) {
        return unreadable(StructuralFault.MTI_NOT_NUMERIC, 0, 0, MTI_LENGTH);
      }
    }
    Optional<Mti> mti = Mti.fromCode(new String(body, 0, MTI_LENGTH, US_ASCII));
    if (mti.isEmpty()) {
      return unreadable(StructuralFault.MTI_NOT_SUPPORTED, 0, 0, MTI_LENGTH);
    }

    int position = MTI_LENGTH;
    List<Integer> bits = Bitmap.read(body, position, 1);
    position += Bitmap.BYTES;
    if (bits.removeIf(bit -> bit == Bitmap.SECONDARY_FOLLOWS)) {
      int left = body.length - position;
      if (left < Bitmap.BYTES) {
        return unreadable(StructuralFault.SECONDARY_BITMAP_MISSING, 0, position, left);
      }
      List<Integer> high = Bitmap.read(body, position, Bitmap.TERTIARY_FOLLOWS);
      if (high.isEmpty()) {
        return unreadable(StructuralFault.SECONDARY_BITMAP_EMPTY, 0, position, Bitmap.BYTES);
      }
      if (high.contains(Bitmap.TERTIARY_FOLLOWS)) {
        return unreadable(
            StructuralFault.TERTIARY_BITMAP, Bitmap.TERTIARY_FOLLOWS, position, Bitmap.BYTES);
      }
      bits.addAll(high);
      position += Bitmap.BYTES;
    }

    // Every bit is looked up before any field is read: after an unknown one,
    // nothing lines up.
    List<Field> fields = new ArrayList<>();
    for (int bit : bits) {
      Optional<Field> field = Field.fromNumber(bit);
      if (field.isEmpty()) {
        int bitmapAt = bit < Bitmap.TERTIARY_FOLLOWS ? MTI_LENGTH : MTI_LENGTH + Bitmap.BYTES;
        return unreadable(StructuralFault.FIELD_NOT_SUPPORTED, bit, bitmapAt, Bitmap.BYTES);
      }
      fields.add(field.get());
    }
    return readFields(mti.get(), fields, body, position);
  }

  /** Where a field was found: its first byte, and the length of its value. */
  private record Position(int offset, int length) {
  }

  private static DecodeResult readFields(Mti mti, List<Field> fields, byte[] body, int from) {
    IsoMessage.Builder wellFormed = IsoMessage.builder(mti);
    Set<Field> malformed = EnumSet.noneOf(Field.class);
    Map<Field, Position> positions = new EnumMap<>(Field.class);
    List<Violation> violations = new ArrayList<>();

    int position = from;
    for (Field field : fields) {
      int start = position;
      int length = field.maxLength();
      // Each length is checked against what is left before anything is read.
      if (field.layout() == Layout.LLVAR) {
        if (body.length - position < PREFIX_LENGTH) {
          return overrun(field, start, PREFIX_LENGTH);
        }
        byte tens = body[position];
        byte units = body[position + 1];
        if (!isDigit(tens) || !isDigit(units)) {
          return unreadable(StructuralFault.BAD_LENGTH_PREFIX, field.number(), start, 0);
        }
        length = (tens - '0') * 10 + units - '0';
        if (length > field.maxLength()) {
          return unreadable(StructuralFault.BAD_LENGTH_PREFIX, field.number(), start, length);
        }
        position += PREFIX_LENGTH;
      }
      if (length > body.length - position) {
        return overrun(field, start, length);
      }
      Optional<String> value = ascii(body, position, length).filter(field::accepts);
      if (value.isPresent()) {
        wellFormed.put(field, value.get());
      } else {
        malformed.add(field);
        violations.add(new Violation(Violation.Kind.BAD_FORMAT, field, start, length));
      }
      positions.put(field, new Position(start, length));
      position += length;
    }
    if (position < body.length) {
      return unreadable(StructuralFault.TRAILING_BYTES, 0, position, body.length - position);
    }

    IsoMessage message = wellFormed.build();
    for (Violation violation : PresenceRules.check(message, malformed)) {
      Position found = positions.get(violation.field());
      violations.add(
          found == null
              ? violation
              : new Violation(violation.kind(), violation.field(), found.offset(), found.length()));
    }
    if (violations.isEmpty()) {
      return new DecodeResult.Valid(message);
    }
    violations.sort(Comparator.comparing(Violation::field));
    return new DecodeResult.Invalid(message, violations);
  }

  /**
   * The text of a slice, or empty if a byte is above 0x7F, which Java would
   * replace silently.
   */
  static Optional<String> ascii(byte[] body, int offset, int length) {
    for (int i = offset; i < offset + length; i++) {
      if (body[i] < 0) {
        return Optional.empty();
      }
    }
    return Optional.of(new String(body, offset, length, US_ASCII));
  }

  private static boolean isDigit(byte b) {
    return b >= '0' && b <= '9';
  }

  private static void write(ByteArrayOutputStream out, String text) {
    out.writeBytes(text.getBytes(US_ASCII));
  }

  private static DecodeResult overrun(Field field, int offset, int length) {
    return unreadable(StructuralFault.FIELD_OVERRUNS_MESSAGE, field.number(), offset, length);
  }

  private static DecodeResult unreadable(StructuralFault fault, int field, int offset, int length) {
    return new DecodeResult.Unreadable(fault, field, offset, length);
  }
}
