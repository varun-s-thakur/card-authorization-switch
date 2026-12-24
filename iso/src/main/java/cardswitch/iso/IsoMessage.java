package cardswitch.iso;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/**
 * One message: its type and its fields. It can't be changed once built. Values are stored as they
 * are on the wire, padding included, and each follows its field's format. Whether the right fields
 * are present for the type is not checked here but by {@link IsoCodec}.
 *
 * <p>The card number is held only as a {@link Pan}, so no printed form of a message shows field 2
 * in full. What a sender puts in another field is printed, except as {@link #toString()} says, so
 * log single fields and never a whole message.
 */
public final class IsoMessage {

  /** A run of digits long enough to be a card number. */
  private static final Pattern CARD_LIKE = Pattern.compile("[0-9]{12,}");

  private final Mti mti;
  private final Optional<Pan> pan;
  private final Map<Field, String> values;

  private IsoMessage(Builder builder) {
    this.mti = builder.mti;
    this.pan = Optional.ofNullable(builder.pan);
    this.values = new EnumMap<>(builder.values);
  }

  public static Builder builder(Mti mti) {
    return new Builder(Objects.requireNonNull(mti, "mti"));
  }

  public Mti mti() {
    return mti;
  }

  public boolean has(Field field) {
    return field == Field.PAN ? pan.isPresent() : values.containsKey(field);
  }

  /** The fields present, in ascending order. */
  public Set<Field> fields() {
    Set<Field> fields = EnumSet.noneOf(Field.class);
    fields.addAll(values.keySet());
    if (pan.isPresent()) {
      fields.add(Field.PAN);
    }
    return Collections.unmodifiableSet(fields);
  }

  /**
   * A field's value as on the wire.
   *
   * @throws IllegalArgumentException for {@link Field#PAN}, which is read with {@link #pan()}
   */
  public Optional<String> get(Field field) {
    if (field == Field.PAN) {
      throw new IllegalArgumentException("field 2 is read with pan()");
    }
    return Optional.ofNullable(values.get(field));
  }

  public Optional<Pan> pan() {
    return pan;
  }

  /** Field 4, in minor units. */
  public OptionalLong amount() {
    String amount = values.get(Field.AMOUNT);
    return amount == null ? OptionalLong.empty() : OptionalLong.of(Long.parseLong(amount));
  }

  public Optional<ResponseCode> responseCode() {
    return get(Field.RESPONSE_CODE).flatMap(ResponseCode::fromCode);
  }

  /** What the encoder writes for a field that is present, the card number in full. */
  String wireValue(Field field) {
    return field == Field.PAN ? pan.orElseThrow().digits() : get(field).orElseThrow();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof IsoMessage message
        && mti == message.mti
        && pan.equals(message.pan)
        && values.equals(message.values);
  }

  @Override
  public int hashCode() {
    return Objects.hash(mti, pan, values);
  }

  /**
   * The fields as on the wire, except that the card number is masked, and so is a run of 12 or more
   * digits in the merchant ID, where a sender could have put one.
   */
  @Override
  public String toString() {
    StringJoiner text = new StringJoiner(", ", "IsoMessage[", "]");
    text.add("mti=" + mti.code());
    pan.ifPresent(number -> text.add(Field.PAN.number() + "=" + number.masked()));
    values.forEach((field, value) -> text.add(field.number() + "=" + printed(field, value)));
    return text.toString();
  }

  private static String printed(Field field, String value) {
    if (field != Field.MERCHANT_ID) {
      return value;
    }
    return CARD_LIKE.matcher(value).replaceAll(run -> new Pan(run.group()).masked());
  }

  /** Collects the fields of one message. Not thread-safe. */
  public static final class Builder {

    private final Mti mti;
    private Pan pan;
    private final Map<Field, String> values = new EnumMap<>(Field.class);

    private Builder(Mti mti) {
      this.mti = mti;
    }

    /**
     * Sets a field. A short value of a fixed-width field is padded.
     *
     * @throws IllegalArgumentException if the value is empty, too long or breaks the field's format
     * @throws IllegalStateException if the field is already set
     */
    public Builder set(Field field, String value) {
      String wireValue = field.pad(value);
      if (value.isEmpty() || !field.accepts(wireValue)) {
        throw new IllegalArgumentException(
            "field " + field.number() + ": bad value of length " + value.length());
      }
      return put(field, wireValue);
    }

    public Builder pan(Pan number) {
      return put(Field.PAN, number.digits());
    }

    public Builder amount(long minorUnits) {
      return set(Field.AMOUNT, Long.toString(minorUnits));
    }

    public Builder responseCode(ResponseCode code) {
      return set(Field.RESPONSE_CODE, code.code());
    }

    /** Sets a value that already follows the field's format. */
    Builder put(Field field, String wireValue) {
      if (field == Field.PAN ? pan != null : values.containsKey(field)) {
        throw new IllegalStateException("field " + field.number() + " is already set");
      }
      if (field == Field.PAN) {
        pan = new Pan(wireValue);
      } else {
        values.put(field, wireValue);
      }
      return this;
    }

    public IsoMessage build() {
      return new IsoMessage(this);
    }
  }
}
