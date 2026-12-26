package cardswitch.server.card;

/**
 * The keyed hash of a stored card number. {@link PanVault#matches} compares a card with it.
 *
 * <p>Not a record: one with an array would compare the array by identity.
 */
public final class PanHash {

  private final byte[] value;
  private final int keyVersion;

  /**
   * @param value HMAC-SHA-256 of the digits
   * @param keyVersion which pair of keys made it
   */
  public PanHash(byte[] value, int keyVersion) {
    this.value = value.clone();
    this.keyVersion = keyVersion;
  }

  byte[] value() {
    return value.clone();
  }

  public int keyVersion() {
    return keyVersion;
  }

  @Override
  public String toString() {
    return "PanHash[keyVersion=" + keyVersion + "]";
  }
}
