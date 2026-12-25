package cardswitch.server.card;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

/** Fresh random keys for a test, so that none is ever written in a file. */
public final class TestKeys {

  private TestKeys() {}

  /** The three variables, as they would come from the environment. */
  public static Map<String, String> environment(int version) {
    return Map.of(
        "PAN_ENCRYPTION_KEY", randomKey(),
        "PAN_HMAC_KEY", randomKey(),
        "PAN_KEY_VERSION", Integer.toString(version));
  }

  public static PanVault vault() {
    return new PanVault(PanKeys.fromEnvironment(environment(1)));
  }

  private static String randomKey() {
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    return Base64.getEncoder().encodeToString(key);
  }
}
