package cardswitch.acquirer;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class StanCounterTest {

  @Test
  void startsAt000001AndCountsUp() {
    StanCounter stans = new StanCounter();

    assertThat(stans.next()).isEqualTo("000001");
    assertThat(stans.next()).isEqualTo("000002");
  }

  @Test
  void after999999ComesAt000001() {
    StanCounter stans = new StanCounter(999_999);

    assertThat(stans.next()).isEqualTo("999999");
    assertThat(stans.next()).isEqualTo("000001");
  }
}
