package cardswitch.server.card;

import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

/**
 * The pair of keys that protects stored card numbers, and the version that names the pair
 * (docs/design.md section 22). Nothing here prints a key.
 */
public final class PanKeys {

  private static final String ENCRYPTION_KEY = "PAN_ENCRYPTION_KEY";
  private static final String HMAC_KEY = "PAN_HMAC_KEY";
  private static final String KEY_VERSION = "PAN_KEY_VERSION";
  private static final int KEY_BYTES = 32;
  private static final int HIGHEST_VERSION = Short.MAX_VALUE;

  private final SecretKey encryptionKey;
  private final SecretKey hmacKey;
  private final int version;

  private PanKeys(byte[] encryptionKey, byte[] hmacKey, int version) {
    this.encryptionKey = new SecretKeySpec(encryptionKey, "AES");
    this.hmacKey = new SecretKeySpec(hmacKey, "HmacSHA256");
    this.version = version;
  }

  /**
   * Reads {@code PAN_ENCRYPTION_KEY}, {@code PAN_HMAC_KEY} and {@code PAN_KEY_VERSION}.
   *
   * @throws IllegalArgumentException if one is missing or wrong. The message names the variable and
   *     never holds its value.
   */
  public static PanKeys fromEnvironment(Map<String, String> environment) {
    byte[] encryption = key(environment, ENCRYPTION_KEY);
    byte[] hmac = key(environment, HMAC_KEY);
    if (MessageDigest.isEqual(encryption, hmac)) {
      throw new IllegalArgumentException(ENCRYPTION_KEY + " and " + HMAC_KEY + " must differ");
    }
    return new PanKeys(encryption, hmac, version(environment));
  }

  SecretKey encryptionKey() {
    return encryptionKey;
  }

  SecretKey hmacKey() {
    return hmacKey;
  }

  int version() {
    return version;
  }

  @Override
  public String toString() {
    return "PanKeys[version=" + version + "]";
  }

  private static byte[] key(Map<String, String> environment, String name) {
    byte[] key;
    try {
      key = Base64.getDecoder().decode(value(environment, name));
    } catch (IllegalArgumentException e) {
      // Without the cause: the decoder's message quotes a character of the key.
      key = new byte[0];
    }
    if (key.length != KEY_BYTES) {
      throw new IllegalArgumentException(name + " must be " + KEY_BYTES + " bytes in Base64");
    }
    return key;
  }

  private static int version(Map<String, String> environment) {
    String text = value(environment, KEY_VERSION);
    int version;
    try {
      version = Integer.parseInt(text);
    } catch (NumberFormatException e) {
      // Without the cause: its message quotes the value, which may be a key in the wrong variable.
      version = 0;
    }
    if (version < 1 || version > HIGHEST_VERSION) {
      throw new IllegalArgumentException(KEY_VERSION + " must be 1 to " + HIGHEST_VERSION);
    }
    return version;
  }

  /** A missing value reads as an empty one, which every check above refuses. */
  private static String value(Map<String, String> environment, String name) {
    return environment.getOrDefault(name, "").strip();
  }
}
