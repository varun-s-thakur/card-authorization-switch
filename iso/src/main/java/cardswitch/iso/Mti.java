package cardswitch.iso;

import java.util.Arrays;
import java.util.Optional;
import java.util.Set;

/** The message types of the subset. */
public enum Mti {
  NETWORK_REQUEST("0800"),
  NETWORK_RESPONSE("0810"),
  AUTHORIZATION_REQUEST("0100"),
  AUTHORIZATION_RESPONSE("0110"),
  REVERSAL_REQUEST("0400"),
  REVERSAL_RESPONSE("0410"),
  REVERSAL_ADVICE("0420"),
  REVERSAL_ADVICE_REPEAT("0421"),
  REVERSAL_ADVICE_RESPONSE("0430");

  private final String code;

  Mti(String code) {
    this.code = code;
  }

  /** The four digits on the wire. */
  public String code() {
    return code;
  }

  /** The type that answers this one; empty if this type is itself a response. */
  public Optional<Mti> response() {
    return switch (this) {
      case NETWORK_REQUEST -> Optional.of(NETWORK_RESPONSE);
      case AUTHORIZATION_REQUEST -> Optional.of(AUTHORIZATION_RESPONSE);
      case REVERSAL_REQUEST -> Optional.of(REVERSAL_RESPONSE);
      case REVERSAL_ADVICE, REVERSAL_ADVICE_REPEAT -> Optional.of(REVERSAL_ADVICE_RESPONSE);
      case NETWORK_RESPONSE, AUTHORIZATION_RESPONSE, REVERSAL_RESPONSE, REVERSAL_ADVICE_RESPONSE ->
          Optional.empty();
    };
  }

  /**
   * The fields a response of this type copies from its request (docs/design.md section 13), in
   * ascending order. Empty for a request, and never the card number.
   */
  public Set<Field> echoedFields() {
    return PresenceRules.echoedBy(this);
  }

  public static Optional<Mti> fromCode(String code) {
    return Arrays.stream(values()).filter(mti -> mti.code.equals(code)).findFirst();
  }
}
