package cardswitch.iso;

import java.util.Arrays;
import java.util.Optional;

/** The values field 39 can take. */
public enum ResponseCode {
  APPROVED("00"),
  DO_NOT_HONOUR("05"),
  INVALID_TRANSACTION("12"),
  INVALID_CARD_NUMBER("14"),
  FORMAT_ERROR("30"),
  INSUFFICIENT_FUNDS("51"),
  EXCEEDS_LIMIT("61"),
  RESPONSE_RECEIVED_LATE("68"),
  ISSUER_UNAVAILABLE("91"),
  DUPLICATE("94"),
  SYSTEM_ERROR("96");

  private final String code;

  ResponseCode(String code) {
    this.code = code;
  }

  /** The two characters on the wire. */
  public String code() {
    return code;
  }

  public static Optional<ResponseCode> fromCode(String code) {
    return Arrays.stream(values()).filter(value -> value.code.equals(code)).findFirst();
  }
}
