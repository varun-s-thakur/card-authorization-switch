package cardswitch.server.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import cardswitch.iso.Pan;
import cardswitch.iso.SampleMessages;
import cardswitch.iso.card.TestCards;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PanVaultTest {

  private static final String ROW = "00000123456|000001|2026-12-24T09:59:58Z";

  private final PanVault vault = TestKeys.vault();
  private final Pan card = SampleMessages.card();

  @ParameterizedTest
  @ValueSource(ints = {12, 16, 19})
  void protectedCard_isRevealed(int length) {
    Pan pan = TestCards.generate("999999", length, new SplittableRandom(length));

    ProtectedPan stored = vault.protect(pan, ROW);

    assertThat(vault.reveal(stored, ROW)).isEqualTo(pan);
    assertThat(stored.masked()).isEqualTo(pan.masked());
    assertThat(stored.ciphertext()).as("nonce, digits, tag").hasSize(12 + length + 16);
    assertThat(stored.hash()).hasSize(32);
    assertThat(stored.keyVersion()).isEqualTo(1);
  }

  @Test
  void sameCardTwice_hasAnotherCiphertext_andTheSameHash() {
    ProtectedPan first = vault.protect(card, ROW);
    ProtectedPan second = vault.protect(card, ROW);

    assertThat(first.ciphertext()).isNotEqualTo(second.ciphertext());
    assertThat(first.hash()).isEqualTo(second.hash());
  }

  @Test
  void anotherCardOrAnotherKey_hasAnotherHash() {
    Pan other = TestCards.generate("999999", 16, new SplittableRandom(1));
    byte[] hash = vault.protect(card, ROW).hash();

    assertThat(vault.protect(other, ROW).hash()).isNotEqualTo(hash);
    assertThat(TestKeys.vault().protect(card, ROW).hash()).isNotEqualTo(hash);
  }

  @Test
  void hash_matchesItsCardOnly() {
    Pan other = TestCards.generate("999999", 16, new SplittableRandom(1));
    PanHash hash = new PanHash(vault.protect(card, ROW).hash(), 1);

    assertThat(vault.canCompare(hash)).isTrue();
    assertThat(vault.matches(card, hash)).isTrue();
    assertThat(vault.matches(other, hash)).isFalse();
  }

  /** A plain no would call every copy another purchase. */
  @Test
  void hashOfOtherKeys_isNotCompared() {
    PanHash hash = new PanHash(vault.protect(card, ROW).hash(), 2);

    assertThat(vault.canCompare(hash)).isFalse();
    assertThatIllegalArgumentException()
        .isThrownBy(() -> vault.matches(card, hash))
        .satisfies(refused -> assertHidden(refused.toString()));
  }

  @Test
  void anyChangedByte_isNoticed() {
    ProtectedPan stored = vault.protect(card, ROW);

    for (int i = 0; i < stored.ciphertext().length; i++) {
      byte[] changed = stored.ciphertext();
      changed[i] ^= 1;
      assertUnreadable(vault, copy(stored, changed, 1), ROW);
    }
  }

  @Test
  void anotherRowsContext_isNoticed() {
    ProtectedPan stored = vault.protect(card, ROW);

    assertUnreadable(vault, stored, ROW.replace("000001", "000002"));
  }

  @Test
  void anotherKeyVersion_isRefused_andIsPartOfWhatIsAuthenticated() {
    Map<String, String> environment = TestKeys.environment(1);
    Map<String, String> renamed = new HashMap<>(environment);
    renamed.put("PAN_KEY_VERSION", "2");
    PanVault two = new PanVault(PanKeys.fromEnvironment(renamed));
    ProtectedPan stored = new PanVault(PanKeys.fromEnvironment(environment)).protect(card, ROW);

    assertUnreadable(two, stored, ROW);
    // The same keys, and a row whose version column was changed to match.
    assertUnreadable(two, copy(stored, stored.ciphertext(), 2), ROW);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 12, 27})
  void truncatedCiphertext_isRefused(int length) {
    ProtectedPan stored = vault.protect(card, ROW);

    assertUnreadable(vault, copy(stored, new byte[length], 1), ROW);
  }

  @Test
  void storedForm_holdsAndPrintsNoFullNumber() {
    ProtectedPan stored = vault.protect(card, ROW);

    assertHidden(stored.toString());
    assertHidden(new String(stored.ciphertext(), StandardCharsets.ISO_8859_1));
  }

  @Test
  void arraysGivenOut_areCopies() {
    ProtectedPan stored = vault.protect(card, ROW);

    stored.ciphertext()[0] ^= 1;
    stored.hash()[0] ^= 1;

    assertThat(vault.reveal(stored, ROW)).isEqualTo(card);
    assertThat(stored.hash()).isEqualTo(vault.protect(card, ROW).hash());
  }

  private static ProtectedPan copy(ProtectedPan stored, byte[] ciphertext, int version) {
    return new ProtectedPan(stored.masked(), ciphertext, stored.hash(), version);
  }

  private void assertUnreadable(PanVault reader, ProtectedPan stored, String context) {
    assertThatExceptionOfType(UnreadablePanException.class)
        .isThrownBy(() -> reader.reveal(stored, context))
        .satisfies(refused -> assertHidden(refused.toString()));
  }

  // Not doesNotContain: its message would print the number.
  private void assertHidden(String text) {
    assertThat(text.contains(card.digits())).as("the full number is visible").isFalse();
  }
}
