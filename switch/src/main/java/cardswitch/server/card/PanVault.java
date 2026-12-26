package cardswitch.server.card;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

import cardswitch.iso.Pan;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Turns a card number into what may be stored, and back (docs/design.md section 22): AES-256-GCM to
 * get it back, HMAC-SHA-256 to find rows with the same card. Safe for use by many threads: the
 * cipher objects are made for each call.
 *
 * <p>The {@code context} binds a ciphertext to its row. {@link #reveal} needs the same one, so a
 * ciphertext copied to another row can't be read.
 */
public final class PanVault {

  private static final int NONCE_BYTES = 12;
  private static final int TAG_BITS = 128;

  private final PanKeys keys;
  private final SecureRandom random = new SecureRandom();

  public PanVault(PanKeys keys) {
    this.keys = Objects.requireNonNull(keys, "keys");
  }

  public ProtectedPan protect(Pan pan, String context) {
    byte[] digits = pan.digits().getBytes(US_ASCII);
    byte[] nonce = new byte[NONCE_BYTES];
    random.nextBytes(nonce);
    try {
      Cipher cipher = cipher(Cipher.ENCRYPT_MODE, nonce, context);
      ByteBuffer stored = ByteBuffer.allocate(NONCE_BYTES + cipher.getOutputSize(digits.length));
      stored.put(nonce).put(cipher.doFinal(digits));
      return new ProtectedPan(pan.masked(), stored.array(), hash(digits), keys.version());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("the JDK can't encrypt with AES-GCM", e);
    }
  }

  /**
   * The card number back from its stored form.
   *
   * @throws UnreadablePanException if the bytes were changed, belong to another row or were made
   *     with other keys
   */
  public Pan reveal(ProtectedPan stored, String context) {
    if (stored.keyVersion() != keys.version()) {
      throw new UnreadablePanException(
          "made with key version " + stored.keyVersion() + ", loaded is " + keys.version(), null);
    }
    byte[] bytes = stored.ciphertext();
    if (bytes.length <= NONCE_BYTES) {
      throw new UnreadablePanException("too short: " + bytes.length + " bytes", null);
    }
    try {
      Cipher cipher = cipher(Cipher.DECRYPT_MODE, Arrays.copyOf(bytes, NONCE_BYTES), context);
      byte[] digits = cipher.doFinal(bytes, NONCE_BYTES, bytes.length - NONCE_BYTES);
      return new Pan(new String(digits, US_ASCII));
    } catch (GeneralSecurityException e) {
      throw new UnreadablePanException("changed, from another row or made with other keys", e);
    }
  }

  /** Whether {@link #matches} can compare with this hash: it needs the keys that made it. */
  public boolean canCompare(PanHash stored) {
    return stored.keyVersion() == keys.version();
  }

  /**
   * Whether the hash is that of this card.
   *
   * @throws IllegalArgumentException if the hash was made with other keys. The answer would be no
   *     for the same card too
   */
  public boolean matches(Pan pan, PanHash stored) {
    if (!canCompare(stored)) {
      throw new IllegalArgumentException(
          "made with key version " + stored.keyVersion() + ", loaded is " + keys.version());
    }
    try {
      return MessageDigest.isEqual(hash(pan.digits().getBytes(US_ASCII)), stored.value());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("the JDK can't make an HMAC-SHA-256", e);
    }
  }

  private Cipher cipher(int mode, byte[] nonce, String context) throws GeneralSecurityException {
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(mode, keys.encryptionKey(), new GCMParameterSpec(TAG_BITS, nonce));
    cipher.updateAAD((keys.version() + "|" + context).getBytes(UTF_8));
    return cipher;
  }

  private byte[] hash(byte[] digits) throws GeneralSecurityException {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(keys.hmacKey());
    return mac.doFinal(digits);
  }
}
