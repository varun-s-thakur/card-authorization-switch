package cardswitch.server.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class IdempotencyKeyTest {

  private static final Instant SENT = Instant.parse("2026-12-24T09:59:58Z");

  @Test
  void acquirerIdWithAndWithoutLeadingZeros_isOneKey() {
    IdempotencyKey key = new IdempotencyKey("123456", "000001", SENT);

    assertThat(key).isEqualTo(new IdempotencyKey("00000123456", "000001", SENT));
    assertThat(key.panContext()).isEqualTo("00000123456|000001|2026-12-24T09:59:58Z");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 12})
  void acquirerIdOfAnImpossibleLength_isRefused(int length) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new IdempotencyKey("1".repeat(length), "000001", SENT));
  }

  @Test
  void fractionOfASecond_isRefused() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new IdempotencyKey("123456", "000001", SENT.plusMillis(1)));
  }
}
