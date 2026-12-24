package cardswitch.server.card;

import java.util.Objects;

/**
 * A card number as it is stored: masked, encrypted and hashed. The full number is not in here; only
 * {@link PanVault#reveal} gets it back.
 */
public final class ProtectedPan {

  private final String masked;
  private final byte[] ciphertext;
  private final byte[] hash;
  private final int keyVersion;

  /**
   * @param masked first 6, stars, last 4
   * @param ciphertext nonce, encrypted digits and tag, in that order
   * @param hash HMAC-SHA-256 of the digits: equal for equal cards
   * @param keyVersion which pair of keys made the two
   */
  public ProtectedPan(String masked, byte[] ciphertext, byte[] hash, int keyVersion) {
    this.masked = Objects.requireNonNull(masked, "masked");
    this.ciphertext = ciphertext.clone();
    this.hash = hash.clone();
    this.keyVersion = keyVersion;
  }

  public String masked() {
    return masked;
  }

  public byte[] ciphertext() {
    return ciphertext.clone();
  }

  public byte[] hash() {
    return hash.clone();
  }

  public int keyVersion() {
    return keyVersion;
  }

  @Override
  public String toString() {
    return "ProtectedPan[" + masked + ", keyVersion=" + keyVersion + "]";
  }
}
